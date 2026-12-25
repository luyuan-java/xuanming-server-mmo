package com.game.battle.engine;

import static com.game.proto.eBattleActionType.*;
import static com.game.proto.eBattleEventType.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.game.proto.*;
import com.game.table.ConfigTables;
import com.game.table.SkillTable;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class ConfiguredBattleCatalogTest {
    private static final ConfigTables TABLES = ConfigTables.load(Path.of("../config-data/tables"));
    private static final TableBattleData DATA = new TableBattleData(TABLES, TestTables.rewardConfig());
    private static final long SELF = 101, ALLY = 102, ENEMY = 201;

    private static CreateBattleRequest.Builder request() {
        var request = TestBattles.request(3,20261117);
        for (long id : new long[]{SELF,ALLY,ENEMY,202}) {
            var player = TestBattles.addPlayer(request,id,id < ENEMY ? 0 : 1,5000,10000,0,0,0,id < ENEMY ? 200 : 50);
            player.setLevel(30).setMaxMana(10000).setMagicAttack(600).setPhysicalAttack(500).clearSkillTableIds();
            player.getBaseAttributesBuilder().setMana(10000);
            var pet = TestBattles.addPet(player,id+1000,5000,10000,0,100,500);
            pet.setMaxMana(10000).setMagicAttack(600).getBaseAttributesBuilder().setMana(10000);
        }
        return request;
    }

    private static void learn(CreateBattleRequest.Builder request, int skill, boolean pet) {
        var owner = request.getPlayersBuilder(0);
        if (pet) owner.getPetsBuilder(0).putSkillRanks(skill,1).addSkillTableIds(skill);
        else owner.putSkillRanks(skill,1).addSkillTableIds(skill);
    }

    private static long pet(TurnBattleEngine engine, long owner) {
        return TestBattles.petActor(engine.buildStateSnapshot(),owner+1000).getActorId();
    }

    private static TurnResultS2C cast(TurnBattleEngine engine, int id, boolean pet) {
        var skill = DATA.skill(id).orElseThrow();
        long actor = pet ? pet(engine,SELF) : SELF;
        long target = skill.getTargetTeam() == 3 ? actor : skill.getTargetTeam() == 1 ? pet(engine,ENEMY) : ALLY;
        defendAll(engine);
        var action = TestBattles.action(BATTLE_ACTION_SKILL,target,id);
        assertThat(engine.validateOwnedAction(SELF,actor,action)).as("技能 %s，主体 %s",id,actor).isEqualTo(ActionChecks.SUCCESS);
        engine.submitOwnedAction(SELF,actor,action);
        return engine.resolveCurrentRound();
    }

    private static void defendAll(TurnBattleEngine engine) {
        for (var unit : engine.buildStateSnapshot().getActorsList()) {
            long owner = unit.getOwnerPlayerId() == 0 ? unit.getActorId() : unit.getOwnerPlayerId();
            engine.submitOwnedAction(owner,unit.getActorId(),TestBattles.action(BATTLE_ACTION_DEFEND));
        }
    }

    @Test void 宝宝群攻按两目标上限保留主目标且相同种子可回放() {
        var request = request();
        learn(request,10002,true);
        var first = TestBattles.start(request,DATA);
        var replay = TestBattles.start(request,DATA);
        long source = pet(first,SELF), selected = pet(first,ENEMY);
        var result = cast(first,10002,true);
        assertThat(result).isEqualTo(cast(replay,10002,true));
        var hits = result.getEventsList().stream().filter(e -> e.getEventType() == BATTLE_EVENT_DAMAGE && e.getSourceId() == source
                && e.getSkillTableId() == 10002).map(BattleEventItem::getTargetId).toList();
        assertThat(hits).hasSize(2).doesNotHaveDuplicates().contains(selected);
    }

    /** 点中的目标在出手前被队友打倒：技能换人照常放出；付气血的技能不换人，也不付代价。 */
    @Test void 目标先倒下时换人施放_付气血的技能作废且不付代价() {
        for (int skill : new int[]{10002, 11013}) {
            var request = request();
            learn(request,skill,true);
            request.getPlayersBuilder(1).getBaseAttributesBuilder().setSpeed(300);
            request.getPlayersBuilder(2).getBaseAttributesBuilder().setHealth(1);
            var engine = TestBattles.start(request,DATA);
            long source = pet(engine,SELF);
            defendAll(engine);
            engine.submitOwnedAction(ALLY,ALLY,TestBattles.action(BATTLE_ACTION_ATTACK,ENEMY));
            var action = TestBattles.action(BATTLE_ACTION_SKILL,ENEMY,skill);
            assertThat(engine.validateOwnedAction(SELF,source,action)).as("技能 %s",skill).isEqualTo(ActionChecks.SUCCESS);
            engine.submitOwnedAction(SELF,source,action);
            var result = engine.resolveCurrentRound();
            assertThat(TestBattles.stateActor(result.getState(),ENEMY).getIsDead()).isTrue();
            assertThat(result.getEventsList()).as("技能 %s",skill)
                    .filteredOn(e -> e.getEventType() == BATTLE_EVENT_SKILL && e.getSourceId() == source).hasSize(skill == 10002 ? 1 : 0);
            assertThat(TestBattles.stateActor(result.getState(),source).getAttributes().getHealth()).isEqualTo(5000);
        }
    }

    /** C++ SavedCommandHealsTheMostInjuredAllyAndNeverRetargetsHealthCostSkill。 */
    @Test void 自动指令每回合治疗最重伤的队友_付气血的技能不替玩家换目标也不带到下一局() {
        var request = request();
        request.getPlayersBuilder(0).getPetsBuilder(0).getBaseAttributesBuilder().setHealth(1000);
        request.getPlayersBuilder(2).getBaseAttributesBuilder().setHealth(1);
        learn(request,10010,false);
        learn(request,11013,true);
        var engine = TestBattles.start(request,DATA);
        long pet = pet(engine,SELF);
        defendAll(engine);
        engine.submitOwnedAction(ALLY,ALLY,TestBattles.action(BATTLE_ACTION_ATTACK,ENEMY));
        engine.submitOwnedAction(SELF,SELF,TestBattles.action(BATTLE_ACTION_SKILL,ALLY,10010)); // 手动点的是半血的队友，宝宝只剩一成血
        engine.submitOwnedAction(SELF,pet,TestBattles.action(BATTLE_ACTION_SKILL,ENEMY,11013));
        assertThat(engine.setActorAuto(SELF,true)).isEqualTo(ActionChecks.SUCCESS);
        engine.saveAutoCommands(SELF,List.of());
        assertThat(TestBattles.stateActor(engine.resolveCurrentRound().getState(),ENEMY).getIsDead()).isTrue();

        var saved = engine.autoCommands(SELF);
        assertThat(saved).as("角色与宝宝各存一条").hasSize(2);
        assertThat(saved.get(1).getActorType()).isEqualTo(eBattleActorType.BATTLE_ACTOR_TYPE_PET);
        assertThat(saved.get(1).getPetId()).isEqualTo(SELF+1000);

        engine.submitOwnedAction(ALLY,ALLY,TestBattles.action(BATTLE_ACTION_DEFEND));
        engine.submitOwnedAction(ENEMY+1,ENEMY+1,TestBattles.action(BATTLE_ACTION_DEFEND));
        var second = engine.resolveCurrentRound();
        var heal = actOf(second,SELF);
        assertThat(heal.getSkillTableId()).isEqualTo(10010);
        assertThat(heal.getTargetId()).isEqualTo(pet);
        assertThat(actOf(second,pet).getEventType()).as("舍命破灵的目标倒了：不替玩家另挑一个人付出气血").isEqualTo(BATTLE_EVENT_ATTACK);

        var next = TestBattles.start(request,DATA);
        assertThat(next.setActorAuto(SELF,true)).isEqualTo(ActionChecks.SUCCESS);
        next.saveAutoCommands(SELF,saved);
        assertThat(next.autoCommands(SELF)).singleElement()
                .satisfies(command -> assertThat(command.getAction().getSkillTableId()).isEqualTo(10010));
    }

    /** C++ FallenCharacterCanStillToggleAutoForLivingPet。 */
    @Test void 角色倒下后宝宝还在场_仍能替它开关自动() {
        var request = request();
        request.getPlayersBuilder(0).getBaseAttributesBuilder().setHealth(1);
        request.getPlayersBuilder(2).getBaseAttributesBuilder().setSpeed(900);
        learn(request,10002,true);
        var engine = TestBattles.start(request,DATA);
        long pet = pet(engine,SELF);
        defendAll(engine);
        engine.submitOwnedAction(ENEMY,ENEMY,TestBattles.action(BATTLE_ACTION_ATTACK,SELF));
        var state = engine.resolveCurrentRound().getState();
        assertThat(TestBattles.stateActor(state,SELF).getIsDead()).isTrue();
        assertThat(TestBattles.stateActor(state,pet).getIsDead()).isFalse();
        for (boolean enabled : new boolean[]{true, false}) {
            assertThat(engine.setActorAuto(SELF,enabled)).isEqualTo(ActionChecks.SUCCESS);
            assertThat(TestBattles.stateActor(engine.buildStateSnapshot(),pet).getIsAuto()).isEqualTo(enabled);
        }
    }

    private static BattleEventItem actOf(TurnResultS2C result, long source) {
        return result.getEventsList().stream()
                .filter(e -> e.getSourceId() == source && (e.getEventType() == BATTLE_EVENT_SKILL || e.getEventType() == BATTLE_EVENT_ATTACK))
                .findFirst().orElseThrow();
    }

    /** 30 级、600 法攻：按攻击折算也是 2×30 + 25%×600 = 210，两种毒只差要不要乘对人系数。 */
    @Test void 按攻击折算的毒在对人战乘对人系数_固定数值的毒不乘() {
        for (boolean attackBased : new boolean[]{true, false}) {
            var request = request();
            learn(request,10019,false);
            var engine = TestBattles.start(request,withBuffPatch((id, b) -> {
                if (id != 100190) return b;
                var poison = b.toBuilder().setApplicationChance(1);
                return (attackBased ? poison : poison.setValueBasis(0).setRatio(0).setPerLevel(0).setFlatValue(210)).build();
            }));
            defendAll(engine);
            engine.submitOwnedAction(SELF,SELF,TestBattles.action(BATTLE_ACTION_SKILL,ENEMY,10019));
            engine.resolveCurrentRound();
            var poison = TestBattles.stateActor(engine.buildStateSnapshot(),ENEMY).getBuffsList().stream()
                    .filter(b -> b.getBuffTableId() == 100190).findFirst().orElseThrow();
            assertThat((double) poison.getSnapshotValue()).as("按攻击折算 %s",attackBased)
                    .isCloseTo(attackBased ? 210 * BattleConstants.PVP_DAMAGE_SCALE : 210, within(1.0));
        }
    }

    @Test void 复苏印在全场伤害后复活同一单位并且只消耗死者的印() {
        var request = request();
        learn(request,10026,false);
        request.getPlayersBuilder(1).getBaseAttributesBuilder().setHealth(1);
        request.getPlayersBuilder(2).putSkillRanks(10002,1).addSkillTableIds(10002);
        var engine = TestBattles.start(request,DATA);
        for (var unit : engine.buildStateSnapshot().getActorsList()) {
            engine.submitOwnedAction(unit.getOwnerPlayerId() != 0 ? unit.getOwnerPlayerId() : unit.getActorId(),
                    unit.getActorId(),TestBattles.action(BATTLE_ACTION_DEFEND));
        }
        engine.submitOwnedAction(SELF,SELF,TestBattles.action(BATTLE_ACTION_SKILL,ALLY,10026));
        engine.submitOwnedAction(ENEMY,ENEMY,TestBattles.action(BATTLE_ACTION_SKILL,ALLY,10002));
        var result = engine.resolveCurrentRound();
        var events = result.getEventsList().stream().filter(e -> e.getTargetId() == ALLY).map(BattleEventItem::getEventType).toList();
        assertThat(events).containsSubsequence(BATTLE_EVENT_DEATH,BATTLE_EVENT_REVIVE);
        var ally = TestBattles.stateActor(result.getState(),ALLY);
        assertThat(ally.getIsDead()).isFalse();
        assertThat(ally.getAttributes().getHealth()).isPositive();
        assertThat(ally.getBuffsList()).noneMatch(b -> b.getBuffTableId() == 100260);
    }

    @Test void 主动牺牲先验证目标后支付且施法者死亡不会取消已接受的治疗() {
        var request = request();
        request.getPlayersBuilder(1).getBaseAttributesBuilder().setHealth(1000);
        learn(request,11016,true);
        var engine = TestBattles.start(request,DATA);
        long source = pet(engine,SELF);
        assertThat(engine.validateOwnedAction(SELF,source,TestBattles.action(BATTLE_ACTION_SKILL,source,11016))).isEqualTo(ActionChecks.SKILL_INVALID_TARGET);
        var result = cast(engine,11016,true);
        var pet = TestBattles.stateActor(result.getState(),source);
        assertThat(pet.getIsDead()).isTrue();
        assertThat(pet.getAbilityUseCountsOrDefault(11016,0)).isEqualTo(1);
        assertThat(TestBattles.stateActor(result.getState(),ALLY).getAttributes().getHealth()).isEqualTo(7000);
    }

    @Test void 入场原件的非退役未知正重使两种来源标为不完整且不能施放() {
        for (int id : new int[]{10007, 999999}) {
            var request = request();
            var owner = request.getPlayersBuilder(0);
            owner.getEquipmentEffectsBuilder().setSupportSourcesComplete(true);
            owner.putSkillRanks(id, 2).addSkillTableIds(id);
            var engine = TestBattles.start(request, DATA);
            var state = TestBattles.stateActor(engine.buildStateSnapshot(), SELF);
            assertThat(state.getSupportEffects().getHealing().getComplete()).isEqualTo(id == 10007);
            assertThat(state.getSupportEffects().getShield().getComplete()).isEqualTo(id == 10007);
            assertThat(state.getSkillTableIdsList()).doesNotContain(id);
            assertThat(state.getSkillRanksMap()).doesNotContainKey(id);
            assertThat(owner.getSkillRanksOrThrow(id)).isEqualTo(2);
        }
    }

    @Test void 宝宝治疗和毒跳各取自己的已存条目且不继承主人加成() {
        for (int skill : new int[]{10010, 10019}) {
            var request = request();
            learn(request,skill,true);
            request.getPlayersBuilder(0).getEquipmentEffectsBuilder().setOutgoingHealBps(3200);
            long[] amounts = new long[2];
            for (int run = 0; run < 2; run++) {
                var cultivation = request.getPlayersBuilder(0).getPetsBuilder(0).getPetCultivationBuilder();
                cultivation.setOutgoingHealBps(run * 1000).setPoisonDamageBps(run * 1000).setMagicDamageBps(10000);
                for (int seed = 1; seed <= 32 && amounts[run] == 0; seed++) {
                    var engine = TestBattles.start(request.setSeed(seed),DATA);
                    long pet = pet(engine,SELF);
                    var result = cast(engine,skill,true);
                    var event = result.getEventsList().stream().filter(e -> e.getSourceId() == pet && e.getSkillTableId() == skill &&
                            (skill == 10010 ? e.getEventType() == BATTLE_EVENT_HEAL
                                    : e.getEventType() == BATTLE_EVENT_DAMAGE && e.getDamageOrigin() == BattleEffect.DOT)).findFirst();
                    if (event.isPresent()) amounts[run] = event.get().getValue();
                }
            }
            // 等级30的 A10 = 20×30，宝宝在对人战放按 pet_pvp_value_pct 300% 算。A19 快照 = (2×30+0.25×600)×0.25（按攻击折算的
            // 持续伤害也乘对人战系数），存快照时舍去小数（52.5 → 52、57.75 → 57），目标先防御，伤害向上取整。
            assertThat(amounts).containsExactly(skill == 10010 ? 1800L : 26L,skill == 10010 ? 1980L : 29L);
        }
    }

    @Test void 普攻触发宝宝已学监听并在本次行动组挂载配置子效果() {
        var request = request();
        request.getPlayersBuilder(0).getPetsBuilder(0).putSkillRanks(13005,1);
        var engine = TestBattles.start(request,DATA);
        long pet = pet(engine,SELF), enemy = pet(engine,ENEMY);
        assertThat(TestBattles.stateActor(engine.buildStateSnapshot(),pet).getBuffsList())
                .anyMatch(b -> b.getSourceSkillId() == 13005 && b.getBuffTableId() == 130050);
        for (var unit : engine.buildStateSnapshot().getActorsList()) {
            engine.submitOwnedAction(unit.getOwnerPlayerId() == 0 ? unit.getActorId() : unit.getOwnerPlayerId(),
                    unit.getActorId(),TestBattles.action(BATTLE_ACTION_DEFEND));
        }
        engine.submitOwnedAction(SELF,pet,TestBattles.action(BATTLE_ACTION_ATTACK,enemy));
        var events = engine.resolveCurrentRound().getEventsList();
        var attack = events.stream().filter(e -> e.getEventType() == BATTLE_EVENT_ATTACK && e.getSourceId() == pet).findFirst().orElseThrow();
        assertThat(events).anyMatch(e -> e.getEventType() == BATTLE_EVENT_BUFF_ADD && e.getBuffTableId() == 130051
                && e.getSourceId() == pet && e.getTargetId() == enemy && e.getGroupId() == attack.getGroupId());
    }

    @Test void 每个正式主动技能都能被许可主体实际施放() {
        // 与 C++ ModernSkillCatalogTest 同口径：正式主动目录不含赛季技能（赛季技能另有 SeasonBattleEngineTest 覆盖）。
        var catalog = TABLES.skill().all().stream().filter(s -> s.getBattleModel() == 1 && s.getSeasonId() == 0).toList();
        assertThat(catalog).hasSize(106);
        // 102 原现代目录 + 18 横向卷宗 H 系 + 71 十季赛季技能 = 191
        assertThat(TABLES.buff().all().stream().filter(b -> b.getBattleOp() != 0).count()).isEqualTo(191);
        assertThat(DATA.skill(10040).orElseThrow().getName()).isEqualTo("太清灵盾");
        assertThat(DATA.skill(10115).orElseThrow().getForbidCopy()).isEqualTo(1);
        assertThat(DATA.skill(10116).orElseThrow().getForbidCopy()).isEqualTo(1);
        assertThat(DATA.skill(12101).orElseThrow().getExclusiveGroup()).isEqualTo(1);
        assertThat(DATA.skill(12102).orElseThrow().getExclusiveGroup()).isEqualTo(1);
        int casts = 0;
        for (SkillTable skill : catalog) {
            if (skill.getAbilityKind() != 1) continue;
            for (int mask : new int[]{1,2}) {
                if ((skill.getCasterMask() & mask) == 0) continue;
                boolean pet = mask == 2;
                var request = request();
                if (!pet && skill.getSeasonId() != 0) {
                    request.getPlayersBuilder(0).setActiveSeasonId(skill.getSeasonId());
                }
                learn(request,skill.getId(),pet);
                var engine = TestBattles.start(request,DATA);
                var result = cast(engine,skill.getId(),pet);
                assertThat(result.getEventsList()).as("技能 %s",skill.getId()).anyMatch(e -> e.getEventType() == BATTLE_EVENT_SKILL && e.getSkillTableId() == skill.getId());
                casts++;
            }
        }
        assertThat(casts).isEqualTo(78);
    }

    @Test void 策略战法副目标按确定性策略补选且一次性攻印随伤害消耗() {
        // 1. S05 逐命斩(10105): 主目标 201，其余 2 个名额按当前气血数值最低选中 203(1000) 与 205(1500)。
        var req = TestBattles.request(3, 20261125);
        for (long id : new long[]{101, 102, 103, 104, 105}) {
            var p = TestBattles.addPlayer(req, id, 0, 5000, 5000, 0, 0, 0, 200);
            p.setLevel(30).setMaxMana(10000).setPhysicalAttack(500).setMagicAttack(500).clearSkillTableIds();
            p.getBaseAttributesBuilder().setMana(10000);
        }
        long[] enemyHps = {9000, 8000, 1000, 7000, 1500};
        for (int i = 0; i < 5; i++) {
            var p = TestBattles.addPlayer(req, 201 + i, 1, enemyHps[i], 10000, 0, 0, 0, 100);
            p.setLevel(30).setMaxMana(10000).setPhysicalAttack(500).setMagicAttack(500).clearSkillTableIds();
            p.getBaseAttributesBuilder().setMana(10000);
        }
        req.getPlayersBuilder(0).putSkillRanks(10105, 1).addSkillTableIds(10105);
        var engine = TestBattles.start(req, DATA);
        for (var unit : engine.buildStateSnapshot().getActorsList()) {
            engine.submitAction(unit.getActorId(), TestBattles.action(BATTLE_ACTION_DEFEND));
        }
        engine.submitAction(101, TestBattles.action(BATTLE_ACTION_SKILL, 201, 10105));
        var r1 = engine.resolveCurrentRound();
        var victims = r1.getEventsList().stream()
                .filter(e -> e.getEventType() == BATTLE_EVENT_DAMAGE && e.getSourceId() == 101 && e.getSkillTableId() == 10105)
                .map(BattleEventItem::getTargetId).distinct().toList();
        assertThat(victims).containsExactlyInAnyOrder(201L, 203L, 205L);

        // 2. S09 授锋战印(10109): 友方物攻最高补选 + 强化下一次物理群攻并一次性消耗。
        var markReq = request();
        learn(markReq, 10109, false);
        learn(markReq, 10002, false);
        markReq.getPlayersBuilder(0).getBaseAttributesBuilder().setSpeed(300);
        markReq.getPlayersBuilder(1).setPhysicalAttack(9999);
        var markEngine = TestBattles.start(markReq, DATA);
        for (var unit : markEngine.buildStateSnapshot().getActorsList()) {
            long owner = unit.getOwnerPlayerId() == 0 ? unit.getActorId() : unit.getOwnerPlayerId();
            markEngine.submitOwnedAction(owner, unit.getActorId(), TestBattles.action(BATTLE_ACTION_DEFEND));
        }
        markEngine.submitOwnedAction(SELF, SELF, TestBattles.action(BATTLE_ACTION_SKILL, SELF, 10109));
        markEngine.resolveCurrentRound();
        var afterMark = markEngine.buildStateSnapshot();
        assertThat(TestBattles.stateActor(afterMark, SELF).getBuffsList()).anyMatch(b -> b.getBuffTableId() == 101090);
        assertThat(TestBattles.stateActor(afterMark, ALLY).getBuffsList()).anyMatch(b -> b.getBuffTableId() == 101090);

        for (var unit : markEngine.buildStateSnapshot().getActorsList()) {
            long owner = unit.getOwnerPlayerId() == 0 ? unit.getActorId() : unit.getOwnerPlayerId();
            markEngine.submitOwnedAction(owner, unit.getActorId(), TestBattles.action(BATTLE_ACTION_DEFEND));
        }
        markEngine.submitOwnedAction(SELF, SELF, TestBattles.action(BATTLE_ACTION_SKILL, ENEMY, 10002));
        markEngine.resolveCurrentRound();
        assertThat(TestBattles.stateActor(markEngine.buildStateSnapshot(), SELF).getBuffsList())
                .noneMatch(b -> b.getBuffTableId() == 101090);
    }

    private static BattleData withBuffPatch(java.util.function.BiFunction<Integer, com.game.table.BuffTable, com.game.table.BuffTable> patch) {
        return new BattleData() {
            @Override public java.util.Optional<com.game.table.BuffTable> buff(int id) {
                return DATA.buff(id).map(b -> patch.apply(id, b));
            }
            @Override public java.util.Optional<com.game.proto.BattleRewardProfile> battleReward(int id) { return DATA.battleReward(id); }
            @Override public java.util.Optional<com.game.table.DungeonTable> dungeon(int id) { return DATA.dungeon(id); }
            @Override public java.util.Optional<com.game.table.MonsterTable> monster(int id) { return DATA.monster(id); }
            @Override public java.util.Optional<com.game.table.SkillTable> skill(int id) { return DATA.skill(id); }
            @Override public java.util.Optional<com.game.table.ItemTable> item(int id) { return DATA.item(id); }
            @Override public java.util.Optional<com.game.table.PetTable> pet(int id) { return DATA.pet(id); }
            @Override public java.util.Optional<com.game.table.SkillPermissionTable> skillPermission(int id) { return DATA.skillPermission(id); }
            @Override public java.util.List<Integer> dungeonMonsterIds(int id) { return DATA.dungeonMonsterIds(id); }
            @Override public int dungeonMonstersPerPlayer(int id) { return DATA.dungeonMonstersPerPlayer(id); }
            @Override public long cooldownDurationMs(int id) { return DATA.cooldownDurationMs(id); }
            @Override public double skillDamage(int id, double lvl) { return DATA.skillDamage(id, lvl); }
            @Override public double buffHealthRegeneration(int id, double lvl, double lost) { return DATA.buffHealthRegeneration(id, lvl, lost); }
            @Override public double buffBonusDamage(int id) { return DATA.buffBonusDamage(id); }
        };
    }

    @Test void 蓄力战法首回合公开charging_skill_id次回合爆发且受冰冻打断清空() {
        var req = request();
        learn(req, 10115, false);
        var engine = TestBattles.start(req, DATA);
        var r1 = cast(engine, 10115, false);
        assertThat(r1.getEventsList()).noneMatch(e -> e.getEventType() == BATTLE_EVENT_DAMAGE && e.getSourceId() == SELF);
        assertThat(TestBattles.stateActor(engine.buildStateSnapshot(), SELF).getChargingSkillId()).isEqualTo(10115);
        // 蓄力中禁止再次施放蓄力技
        assertThat(engine.validateAction(SELF, TestBattles.action(BATTLE_ACTION_SKILL, ENEMY, 10115)))
                .isEqualTo(ActionChecks.SKILL_CANNOT_CAST_IN_STATE);

        for (var unit : engine.buildStateSnapshot().getActorsList()) {
            long owner = unit.getOwnerPlayerId() == 0 ? unit.getActorId() : unit.getOwnerPlayerId();
            engine.submitOwnedAction(owner, unit.getActorId(), TestBattles.action(BATTLE_ACTION_DEFEND));
        }
        var r2 = engine.resolveCurrentRound();
        assertThat(r2.getEventsList()).anyMatch(e -> e.getEventType() == BATTLE_EVENT_DAMAGE
                && e.getSourceId() == SELF && e.getSkillTableId() == 10115 && e.getValue() > 0);
        assertThat(TestBattles.stateActor(engine.buildStateSnapshot(), SELF).getChargingSkillId()).isZero();

        // 第2回合出手前被敌方高速冰冻(10038)打断，不触发蓄力伤害且清除蓄力状态。
        var intReq = request();
        learn(intReq, 10115, false);
        intReq.getPlayersBuilder(2).putSkillRanks(10038, 1).addSkillTableIds(10038);
        intReq.getPlayersBuilder(0).getBaseAttributesBuilder().setSpeed(100);
        intReq.getPlayersBuilder(2).getBaseAttributesBuilder().setSpeed(500);
        BattleData guaranteedFreeze = withBuffPatch((id, b) -> id == 100380 ? b.toBuilder().setApplicationChance(1.0).build() : b);
        var intEngine = TestBattles.start(intReq, guaranteedFreeze);
        cast(intEngine, 10115, false);
        assertThat(TestBattles.stateActor(intEngine.buildStateSnapshot(), SELF).getChargingSkillId()).isEqualTo(10115);
        for (var unit : intEngine.buildStateSnapshot().getActorsList()) {
            long owner = unit.getOwnerPlayerId() == 0 ? unit.getActorId() : unit.getOwnerPlayerId();
            intEngine.submitOwnedAction(owner, unit.getActorId(), TestBattles.action(BATTLE_ACTION_DEFEND));
        }
        intEngine.submitOwnedAction(ENEMY, ENEMY, TestBattles.action(BATTLE_ACTION_SKILL, SELF, 10038));
        var r2Int = intEngine.resolveCurrentRound();
        assertThat(r2Int.getEventsList()).noneMatch(e -> e.getEventType() == BATTLE_EVENT_DAMAGE
                && e.getSourceId() == SELF && e.getSkillTableId() == 10115);
        assertThat(TestBattles.stateActor(intEngine.buildStateSnapshot(), SELF).getChargingSkillId()).isZero();
    }

    @Test void 专精被动禁物禁法且互斥组在引擎开局确定性去重() {
        var req = request();
        learn(req, 12101, false); // E03 灵法专修（禁物）
        learn(req, 12102, false); // E04 霸体专修（与 12101 同 exclusive_group=1，应被去重丢弃）
        learn(req, 10002, false); // 物理主动
        learn(req, 10006, false); // 法术主动
        learn(req, 10010, false); // 治疗
        var engine = TestBattles.start(req, DATA);
        var selfState = TestBattles.stateActor(engine.buildStateSnapshot(), SELF);
        assertThat(selfState.getSkillRanksMap()).containsKey(12101).doesNotContainKey(12102);
        assertThat(engine.validateAction(SELF, TestBattles.action(BATTLE_ACTION_ATTACK, ENEMY)))
                .isEqualTo(ActionChecks.SKILL_CANNOT_CAST_IN_STATE);
        assertThat(engine.validateAction(SELF, TestBattles.action(BATTLE_ACTION_SKILL, ENEMY, 10002)))
                .isEqualTo(ActionChecks.SKILL_CANNOT_CAST_IN_STATE);
        assertThat(engine.validateAction(SELF, TestBattles.action(BATTLE_ACTION_SKILL, ENEMY, 10006)))
                .isEqualTo(ActionChecks.SUCCESS);
        assertThat(engine.validateAction(SELF, TestBattles.action(BATTLE_ACTION_SKILL, SELF, 10010)))
                .isEqualTo(ActionChecks.SUCCESS);
    }

    @Test void 追击封禁连击破绽与净心免控端到端生效() {
        BattleData deterministic = withBuffPatch((id, b) -> switch (id) {
            case 131010 -> b.toBuilder().setTriggerChance(1.0).build();
            case 131011, 100380 -> b.toBuilder().setApplicationChance(1.0).build();
            default -> b;
        });
        var req = request().setSeed(2L); // 对人战行动控制命中率最高 68%（85% × 0.8），取一个截灵落地的种子
        learn(req, 13101, false); // E05 截灵追击
        learn(req, 14101, false); // E07 连击破绽
        learn(req, 14102, false); // E08 净心护阵
        req.getPlayersBuilder(2).putSkillRanks(10038, 1).addSkillTableIds(10038);
        req.getPlayersBuilder(0).getBaseAttributesBuilder().setSpeed(200);
        req.getPlayersBuilder(2).getBaseAttributesBuilder().setSpeed(300);

        var engine = TestBattles.start(req, deterministic);
        var start = engine.buildStateSnapshot();
        assertThat(TestBattles.stateActor(start, ENEMY).getBuffsList()).anyMatch(b -> b.getBuffTableId() == 141010);
        assertThat(TestBattles.stateActor(start, SELF).getBuffsList()).anyMatch(b -> b.getBuffTableId() == 141020);

        for (var unit : start.getActorsList()) {
            long owner = unit.getOwnerPlayerId() == 0 ? unit.getActorId() : unit.getOwnerPlayerId();
            engine.submitOwnedAction(owner, unit.getActorId(), TestBattles.action(BATTLE_ACTION_DEFEND));
        }
        engine.submitOwnedAction(SELF, SELF, TestBattles.action(BATTLE_ACTION_ATTACK, ENEMY));
        engine.submitOwnedAction(ENEMY, ENEMY, TestBattles.action(BATTLE_ACTION_SKILL, SELF, 10038));
        var r1 = engine.resolveCurrentRound();

        assertThat(r1.getEventsList()).anyMatch(e -> e.getEventType() == BATTLE_EVENT_RESIST
                && e.getTargetId() == SELF && e.getBuffTableId() == 100380);
        var afterR1 = engine.buildStateSnapshot();
        assertThat(TestBattles.stateActor(afterR1, SELF).getBuffsList()).noneMatch(b -> b.getBuffTableId() == 141020);
        assertThat(TestBattles.stateActor(afterR1, ENEMY).getBuffsList())
                .anyMatch(b -> b.getBuffTableId() == 141010 && b.getStacks() == 1)
                .anyMatch(b -> b.getBuffTableId() == 131011);
    }

    @Test void 中立治疗和初始护盾预览等于同局实际收益且按独立加成扣蓝() {
        for (int skill : new int[]{10010,10040}) {
            var request = request();
            learn(request,skill,false);
            var eq = request.getPlayersBuilder(0).getEquipmentEffectsBuilder().setOutgoingHealBps(1200)
                    .setShieldCapacityBps(2400).setSupportSourcesComplete(true).putManaReductionBps(skill == 10010 ? 3 : 4,1000);
            for (int kind : new int[]{1,2}) {
                int bonus = kind == 1 ? 1200 : 2400;
                eq.addSupportSourcesBuilder().setKind(1).setEffectKind(kind).setItemId(500+kind).setAffixId(kind).setRawBonusBps(bonus).setEffectiveBonusBps(bonus);
            }
            var engine = TestBattles.start(request,DATA);
            var summary = TestBattles.stateActor(engine.buildStateSnapshot(),SELF).getSupportEffects();
            var preview = summary.getPreviews(0);
            assertThat(preview.getComplete()).isTrue();
            var result = cast(engine,skill,false);
            var mana = result.getEventsList().stream().filter(e -> e.getEventType() == BATTLE_EVENT_MANA && e.getSourceId() == SELF).findFirst().orElseThrow();
            assertThat(mana.getValue()).isEqualTo(preview.getManaCost());
            var event = result.getEventsList().stream().filter(e -> e.getSourceId() == SELF && e.getTargetId() == ALLY
                    && e.getEventType() == (skill == 10010 ? BATTLE_EVENT_HEAL : BATTLE_EVENT_BUFF_ADD)).findFirst().orElseThrow();
            assertThat(skill == 10010 ? event.getValue() : event.getShieldAfter()).isEqualTo(preview.getReferenceValue());
        }
    }

    @Test void 宝宝条目504增加次数盾容量且保持命中次数和持续时间() {
        long[] capacities = new long[2];
        int hits = -1, rounds = -1;
        for (int i = 0; i < 2; i++) {
            var request = request();
            learn(request,11005,true);
            request.getPlayersBuilder(0).getPetsBuilder(0).getPetCultivationBuilder().setShieldCapacityBps(i*3000);
            var engine = TestBattles.start(request,DATA);
            var result = cast(engine,11005,true);
            var shield = result.getEventsList().stream().filter(e -> e.getEventType() == BATTLE_EVENT_BUFF_ADD && e.getShieldAfter() > 0).findFirst().orElseThrow();
            capacities[i] = shield.getShieldAfter();
            var live = TestBattles.stateActor(result.getState(),shield.getTargetId()).getBuffsList().stream()
                    .filter(e -> e.getBuffId() == shield.getBuffInstanceId()).findFirst().orElseThrow();
            if (i == 0) { hits = live.getRemainingHits(); rounds = live.getRemainRounds(); }
            assertThat(live.getRemainingHits()).isPositive().isEqualTo(hits);
            assertThat(live.getRemainRounds()).isEqualTo(rounds);
        }
        assertThat(capacities[1]).isGreaterThan(capacities[0]);
    }

    @Test void 玄镜映法优先复制目标本回合选定技能按自身面板和重数折算且不递归() {
        var req = request();
        req.getPlayersBuilder(0).putSkillRanks(10041, 3).addSkillTableIds(10041);
        req.getPlayersBuilder(0).setMagicAttack(1000).getBaseAttributesBuilder().setSpeed(300);
        // 敌方习得 10006(法攻) 与 10002(物攻)，本回合显式选定 10006，施法者先手仍应精准复制 10006。
        req.getPlayersBuilder(2).putSkillRanks(10002, 1).addSkillTableIds(10002)
                .putSkillRanks(10006, 1).addSkillTableIds(10006);
        req.getPlayersBuilder(2).setMagicAttack(100).getBaseAttributesBuilder().setSpeed(50);

        var engine = TestBattles.start(req, DATA);
        for (var unit : engine.buildStateSnapshot().getActorsList()) {
            long owner = unit.getOwnerPlayerId() == 0 ? unit.getActorId() : unit.getOwnerPlayerId();
            engine.submitOwnedAction(owner, unit.getActorId(), TestBattles.action(BATTLE_ACTION_DEFEND));
        }
        engine.submitOwnedAction(SELF, SELF, TestBattles.action(BATTLE_ACTION_SKILL, ENEMY, 10041));
        engine.submitOwnedAction(ENEMY, ENEMY, TestBattles.action(BATTLE_ACTION_SKILL, SELF, 10006));
        var result = engine.resolveCurrentRound();

        assertThat(result.getEventsList()).anyMatch(e -> e.getEventType() == BATTLE_EVENT_SKILL
                && e.getSourceId() == SELF && e.getSkillTableId() == 10041
                && e.getHitKind() == eBattleHitKind.BATTLE_HIT_NORMAL);
        assertThat(result.getEventsList()).anyMatch(e -> e.getEventType() == BATTLE_EVENT_SKILL
                && e.getSourceId() == SELF && e.getSkillTableId() == 10006
                && e.getHitKind() == eBattleHitKind.BATTLE_HIT_MIRROR);
        var mirroredHit = result.getEventsList().stream()
                .filter(e -> e.getEventType() == BATTLE_EVENT_DAMAGE && e.getSourceId() == SELF
                        && e.getTargetId() == ENEMY && e.getSkillTableId() == 10006
                        && e.getHitKind() == eBattleHitKind.BATTLE_HIT_MIRROR)
                .findFirst().orElseThrow();
        assertThat(mirroredHit.getValue()).isPositive();
        // 10041 瞬发不给目标挂 100410 持久 Buff；被复制技能不进施法者冷却、不额外扣蓝。
        var enemyAfter = TestBattles.stateActor(result.getState(), ENEMY);
        assertThat(enemyAfter.getBuffsList()).noneMatch(b -> b.getBuffTableId() == 100410);
        var selfAfter = TestBattles.stateActor(result.getState(), SELF);
        assertThat(selfAfter.getSkillCooldownRoundsOrDefault(10041, 0)).isEqualTo(2);
        assertThat(selfAfter.getSkillCooldownRoundsOrDefault(10006, 0)).isZero();
        long manaEvents = result.getEventsList().stream()
                .filter(e -> e.getEventType() == BATTLE_EVENT_MANA && e.getSourceId() == SELF).count();
        assertThat(manaEvents).isEqualTo(1);
    }

    @Test void 玄镜映法目标未选技能时按方案A从已学池兜底且全不可复制时发抵抗() {
        // 1. 目标本回合选择防御，但已学 10006 -> 兜底从已学池抽出 10006 释放。
        var fallbackReq = request();
        learn(fallbackReq, 10041, false);
        fallbackReq.getPlayersBuilder(2).putSkillRanks(10006, 1).addSkillTableIds(10006);
        var fallbackEngine = TestBattles.start(fallbackReq, DATA);
        for (var unit : fallbackEngine.buildStateSnapshot().getActorsList()) {
            long owner = unit.getOwnerPlayerId() == 0 ? unit.getActorId() : unit.getOwnerPlayerId();
            fallbackEngine.submitOwnedAction(owner, unit.getActorId(), TestBattles.action(BATTLE_ACTION_DEFEND));
        }
        fallbackEngine.submitOwnedAction(SELF, SELF, TestBattles.action(BATTLE_ACTION_SKILL, ENEMY, 10041));
        var fallbackResult = fallbackEngine.resolveCurrentRound();
        assertThat(fallbackResult.getEventsList()).anyMatch(e -> e.getEventType() == BATTLE_EVENT_SKILL
                && e.getSourceId() == SELF && e.getSkillTableId() == 10006
                && e.getHitKind() == eBattleHitKind.BATTLE_HIT_MIRROR);

        // 2. 目标仅会不可复制技能（10041 本身与 forbid_copy=1 的 10115）-> 发出 RESIST(100410) 且不产生镜像技能。
        var blockedReq = request();
        learn(blockedReq, 10041, false);
        blockedReq.getPlayersBuilder(2).putSkillRanks(10041, 1).addSkillTableIds(10041)
                .putSkillRanks(10115, 1).addSkillTableIds(10115);
        var blockedEngine = TestBattles.start(blockedReq, DATA);
        for (var unit : blockedEngine.buildStateSnapshot().getActorsList()) {
            long owner = unit.getOwnerPlayerId() == 0 ? unit.getActorId() : unit.getOwnerPlayerId();
            blockedEngine.submitOwnedAction(owner, unit.getActorId(), TestBattles.action(BATTLE_ACTION_DEFEND));
        }
        blockedEngine.submitOwnedAction(SELF, SELF, TestBattles.action(BATTLE_ACTION_SKILL, ENEMY, 10041));
        blockedEngine.submitOwnedAction(ENEMY, ENEMY, TestBattles.action(BATTLE_ACTION_SKILL, SELF, 10115));
        var blockedResult = blockedEngine.resolveCurrentRound();
        assertThat(blockedResult.getEventsList()).anyMatch(e -> e.getEventType() == BATTLE_EVENT_RESIST
                && e.getSourceId() == SELF && e.getTargetId() == ENEMY && e.getBuffTableId() == 100410);
        assertThat(blockedResult.getEventsList()).noneMatch(e -> e.getEventType() == BATTLE_EVENT_SKILL
                && e.getSourceId() == SELF && e.getHitKind() == eBattleHitKind.BATTLE_HIT_MIRROR);
    }

    @Test void 玄镜映法复制敌方治疗技能自动切回己方阵营并按折算系数生效() {
        var req = request();
        learn(req, 10041, false);
        req.getPlayersBuilder(0).getBaseAttributesBuilder().setHealth(1000);
        req.getPlayersBuilder(2).getBaseAttributesBuilder().setHealth(1000);
        req.getPlayersBuilder(2).putSkillRanks(10010, 1).addSkillTableIds(10010);
        var engine = TestBattles.start(req, DATA);
        for (var unit : engine.buildStateSnapshot().getActorsList()) {
            long owner = unit.getOwnerPlayerId() == 0 ? unit.getActorId() : unit.getOwnerPlayerId();
            engine.submitOwnedAction(owner, unit.getActorId(), TestBattles.action(BATTLE_ACTION_DEFEND));
        }
        engine.submitOwnedAction(SELF, SELF, TestBattles.action(BATTLE_ACTION_SKILL, ENEMY, 10041));
        engine.submitOwnedAction(ENEMY, ENEMY, TestBattles.action(BATTLE_ACTION_SKILL, ENEMY, 10010));
        var result = engine.resolveCurrentRound();

        // 等级 30 的 A10 原值 600，经 0.85 镜像折算为 510，且作用于己方而非敌方。
        var mirroredHeal = result.getEventsList().stream()
                .filter(e -> e.getEventType() == BATTLE_EVENT_HEAL && e.getSourceId() == SELF && e.getSkillTableId() == 10010)
                .findFirst().orElseThrow();
        assertThat(mirroredHeal.getTargetId()).isEqualTo(SELF);
        assertThat(mirroredHeal.getValue()).isEqualTo(510L);
    }

    @Test void 玄镜映法禁止选择首领目标且携带SkillCopy免疫标时发抵抗() {
        // 1. PVE 副本 3 首领（monster_id=16, is_boss=1）不可被 10041 选定。
        var pve = TestBattles.request(BattleConstants.MATCH_MODE_PVE_SOLO, 20261126).setBattleConfigId(3);
        var player = TestBattles.addPlayer(pve, SELF, 0, 5000, 10000, 0, 0, 0, 200);
        player.setLevel(30).setMaxMana(10000).setMagicAttack(600).setPhysicalAttack(500)
                .clearSkillTableIds().putSkillRanks(10041, 1).addSkillTableIds(10041);
        player.getBaseAttributesBuilder().setMana(10000);
        var pveEngine = TestBattles.start(pve, DATA);
        var boss = pveEngine.buildStateSnapshot().getActorsList().stream()
                .filter(BattleActorState::getIsBoss).findFirst().orElseThrow();
        assertThat(pveEngine.validateAction(SELF, TestBattles.action(BATTLE_ACTION_SKILL, boss.getActorId(), 10041)))
                .isEqualTo(ActionChecks.SKILL_INVALID_TARGET);

        // 2. 目标带有 immune_tag["SkillCopy"] 时发出 RESIST(100410) 且不触发镜像。
        int immuneBuffId = 990041;
        var immuneRow = com.game.table.BuffTable.newBuilder()
                .setId(immuneBuffId).setInfiniteDuration(1).putImmuneTag("SkillCopy", true).build();
        BattleData withImmune = new BattleData() {
            @Override public java.util.Optional<com.game.table.BuffTable> buff(int id) {
                return id == immuneBuffId ? java.util.Optional.of(immuneRow) : DATA.buff(id);
            }
            @Override public java.util.Optional<com.game.proto.BattleRewardProfile> battleReward(int id) { return DATA.battleReward(id); }
            @Override public java.util.Optional<com.game.table.DungeonTable> dungeon(int id) { return DATA.dungeon(id); }
            @Override public java.util.Optional<com.game.table.MonsterTable> monster(int id) { return DATA.monster(id); }
            @Override public java.util.Optional<com.game.table.SkillTable> skill(int id) { return DATA.skill(id); }
            @Override public java.util.Optional<com.game.table.ItemTable> item(int id) { return DATA.item(id); }
            @Override public java.util.Optional<com.game.table.PetTable> pet(int id) { return DATA.pet(id); }
            @Override public java.util.Optional<com.game.table.SkillPermissionTable> skillPermission(int id) { return DATA.skillPermission(id); }
            @Override public java.util.List<Integer> dungeonMonsterIds(int id) { return DATA.dungeonMonsterIds(id); }
            @Override public int dungeonMonstersPerPlayer(int id) { return DATA.dungeonMonstersPerPlayer(id); }
            @Override public long cooldownDurationMs(int id) { return DATA.cooldownDurationMs(id); }
            @Override public double skillDamage(int id, double lvl) { return DATA.skillDamage(id, lvl); }
            @Override public double buffHealthRegeneration(int id, double lvl, double lost) { return DATA.buffHealthRegeneration(id, lvl, lost); }
            @Override public double buffBonusDamage(int id) { return DATA.buffBonusDamage(id); }
        };
        var pvp = request();
        learn(pvp, 10041, false);
        pvp.getPlayersBuilder(2).putSkillRanks(10006, 1).addSkillTableIds(10006)
                .addBuffsBuilder().setBuffId(77).setBuffTableId(immuneBuffId);
        var immuneEngine = TestBattles.start(pvp, withImmune);
        for (var unit : immuneEngine.buildStateSnapshot().getActorsList()) {
            long owner = unit.getOwnerPlayerId() == 0 ? unit.getActorId() : unit.getOwnerPlayerId();
            immuneEngine.submitOwnedAction(owner, unit.getActorId(), TestBattles.action(BATTLE_ACTION_DEFEND));
        }
        immuneEngine.submitOwnedAction(SELF, SELF, TestBattles.action(BATTLE_ACTION_SKILL, ENEMY, 10041));
        immuneEngine.submitOwnedAction(ENEMY, ENEMY, TestBattles.action(BATTLE_ACTION_SKILL, SELF, 10006));
        var immuneResult = immuneEngine.resolveCurrentRound();
        assertThat(immuneResult.getEventsList()).anyMatch(e -> e.getEventType() == BATTLE_EVENT_RESIST
                && e.getSourceId() == SELF && e.getTargetId() == ENEMY && e.getBuffTableId() == 100410);
        assertThat(immuneResult.getEventsList()).noneMatch(e -> e.getEventType() == BATTLE_EVENT_SKILL
                && e.getSourceId() == SELF && e.getHitKind() == eBattleHitKind.BATTLE_HIT_MIRROR);
    }
}
