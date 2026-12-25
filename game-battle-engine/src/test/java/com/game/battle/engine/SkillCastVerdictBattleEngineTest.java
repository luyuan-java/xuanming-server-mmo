package com.game.battle.engine;

import static com.game.battle.engine.TestBattles.action;
import static com.game.battle.engine.TestBattles.petActor;
import static com.game.battle.engine.TestBattles.stateActor;
import static com.game.proto.eBattleActionType.BATTLE_ACTION_ATTACK;
import static com.game.proto.eBattleActionType.BATTLE_ACTION_SKILL;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_ATTACK;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_DAMAGE;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_SKILL;
import static com.game.proto.eBattleSkillBlockReason.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.proto.BattleAction;
import com.game.proto.BattleActorState;
import com.game.proto.BattleBuffEntry;
import com.game.proto.BattleEventItem;
import com.game.proto.BattlePetSnapshot;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.BattleStateS2C;
import com.game.proto.CreateBattleRequest;
import com.game.proto.TurnResultS2C;
import com.game.proto.eBattleSkillBlockReason;
import com.game.table.BuffTable;
import com.game.table.SkillTable;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 逐技能禁用原因与提交应答同源、受控单位不等待，以及职业技能与配置化技能共用的收尾（花印记、触发被动、吃攻击增减）。
 * 移植 C++ {@code skill_trigger_test.cpp} 与 {@code class_skill_test.cpp}；其余触发用例在 {@link GrowingPassiveSkillTest} 与
 * {@link ConfiguredBattleCatalogTest}。
 */
class SkillCastVerdictBattleEngineTest {

    private static final long OWNER = 101;
    private static final long ALLY = 102;
    private static final long ENEMY = 201;
    private static final long SECOND_ENEMY = 202;
    private static final long PET = 1001;

    /** 等待用的空技能：无数值回蓝，不像防御那样影响伤害比较。 */
    private static final int IDLE = 85000;
    private static final int STRIKE = 85001;
    private static final int LISTENER = 85002;
    private static final int CHILD = 85003;
    private static final int HEAL = 85005;
    private static final int CLASS_BOLT = 85006;
    private static final int CLASS_MEND = 85007;
    private static final int SUPPORT_LISTENER = 85008;
    private static final int MARK = 85009;
    private static final int WARD = 85010;
    private static final int CLASS_STRIKE = 85011;
    private static final int CLASS_GUARD = 85012;

    private static final int TAG_PHYSICAL = 1;
    private static final int TAG_MAGIC = 2;
    private static final int TAG_HEAL = 4;
    private static final int TAG_SUPPORT = 8;

    // ---- 逐技能禁用原因 ----

    /** 职业技能没有标签：对敌的按伤害类型折算成物攻 / 法攻，治疗与自身增益只受封灵，结果与同类配置化技能相同。 */
    @Test
    void 三种封印各拦哪些技能_面板原因与提交应答一致() {
        // {封印种类, 物攻, 法攻, 治疗, 增益}
        Object[][] cases = {
                {BattleEffect.SEAL_ACTIVE, BATTLE_SKILL_BLOCK_SEALED_ACTIVE, BATTLE_SKILL_BLOCK_SEALED_ACTIVE,
                        BATTLE_SKILL_BLOCK_SEALED_ACTIVE, BATTLE_SKILL_BLOCK_SEALED_ACTIVE},
                {BattleEffect.SEAL_MAGIC, BATTLE_SKILL_BLOCK_NONE, BATTLE_SKILL_BLOCK_SEALED_MAGIC,
                        BATTLE_SKILL_BLOCK_NONE, BATTLE_SKILL_BLOCK_NONE},
                {BattleEffect.SEAL_PHYSICAL, BATTLE_SKILL_BLOCK_SEALED_PHYSICAL, BATTLE_SKILL_BLOCK_NONE,
                        BATTLE_SKILL_BLOCK_NONE, BATTLE_SKILL_BLOCK_NONE},
        };
        for (Object[] row : cases) {
            MemoryBattleData data = data();
            addPassiveControl(data, (int) row[0]);
            skill(data, CHILD, 1, 1).setActionTags(TAG_MAGIC).setDamageType(0).addEffect(STRIKE);
            skill(data, HEAL, 1, 2).setActionTags(TAG_HEAL).addEffect(HEAL);
            effect(data, HEAL, BattleEffect.HEAL).setFlatValue(10);
            data.addSkill(IDLE).setActionTags(TAG_SUPPORT);
            classSkill(data, CLASS_STRIKE, 1).setDamageType(1);
            classSkill(data, CLASS_BOLT, 1).setDamageType(0);
            classSkill(data, CLASS_MEND, 2).setDamageType(1);
            classSkill(data, CLASS_GUARD, 3).setDamageType(1);
            CreateBattleRequest.Builder request = request();
            learnPassive(request.getPlayersBuilder(0), LISTENER);
            learnActive(request.getPlayersBuilder(0).setClassId(1), CHILD, HEAL, CLASS_STRIKE, CLASS_BOLT, CLASS_MEND, CLASS_GUARD);
            TurnBattleEngine engine = TestBattles.start(request, data);
            BattleActorState owner = viewedBy(engine, OWNER, OWNER);

            BattleAction[] actions = {cast(ENEMY, STRIKE), cast(ENEMY, CHILD), cast(ALLY, HEAL), cast(OWNER, IDLE),
                    cast(ENEMY, CLASS_STRIKE), cast(ENEMY, CLASS_BOLT), cast(ALLY, CLASS_MEND), cast(OWNER, CLASS_GUARD)};
            for (int i = 0; i < actions.length; i++) {
                String label = "封印 " + row[0] + "，技能 " + actions[i].getSkillTableId();
                Object expected = row[i % 4 + 1];
                assertThat(reason(owner, actions[i].getSkillTableId())).as(label).isEqualTo(expected);
                // 面板说能放的提交一定收，说不能放的一定拒
                assertThat(engine.validateAction(OWNER, actions[i])).as(label).isEqualTo(
                        expected == BATTLE_SKILL_BLOCK_NONE ? ActionChecks.SUCCESS : ActionChecks.SKILL_CANNOT_CAST_IN_STATE);
            }
        }
    }

    @Test
    void 禁用原因按折后法力与冷却算_只发给本人和本人宝宝() {
        MemoryBattleData data = data();
        // 本人带被动：耗蓝减半（封顶 30%）。客户端按原价估算会把放得出的技能误标成法力不足。
        skill(data, LISTENER, 2, 3).addInitEffect(LISTENER);
        effect(data, LISTENER, BattleEffect.MODIFIER).setModifierStat(BattleEffect.MANA_COST).setRatio(-.5).setInfiniteDuration(1);
        skill(data, CHILD, 1, 1).setActionTags(TAG_MAGIC).setDamageType(0).addEffect(STRIKE)
                .setManaPercent(.15).setCooldownRounds(3);
        CreateBattleRequest.Builder request = request();
        BattlePetSnapshot.Builder pet = request.getPlayersBuilder(0).addPetsBuilder().setPetId(PET).setOwnerPlayerId(OWNER)
                .setPetTableId(6).setLevel(30).setMaxHealth(10_000).setMaxMana(1000).setPhysicalAttack(100).setMagicAttack(100);
        pet.getBaseAttributesBuilder().setHealth(10_000).setMana(100).setSpeed(250);
        for (int skillId : new int[]{IDLE, STRIKE, CHILD}) {
            pet.addSkillTableIds(skillId).putSkillRanks(skillId, 1);
        }
        for (int index : new int[]{0, 1}) {
            request.getPlayersBuilder(index).getBaseAttributesBuilder().setMana(120); // 原价 150 付不起，折后 105 付得起
            learnActive(request.getPlayersBuilder(index), CHILD);
        }
        learnPassive(request.getPlayersBuilder(0), LISTENER);
        TurnBattleEngine engine = TestBattles.start(request, data);

        assertThat(reason(viewedBy(engine, OWNER, OWNER), CHILD)).isEqualTo(BATTLE_SKILL_BLOCK_NONE);
        assertThat(engine.validateAction(OWNER, cast(ENEMY, CHILD))).isEqualTo(ActionChecks.SUCCESS);
        assertThat(reason(viewedBy(engine, ALLY, ALLY), CHILD)).isEqualTo(BATTLE_SKILL_BLOCK_MANA);
        assertThat(engine.validateAction(ALLY, cast(ENEMY, CHILD))).isEqualTo(ActionChecks.SKILL_CANNOT_CAST_IN_STATE);

        BattleStateS2C.Builder state = engine.buildStateSnapshot().toBuilder();
        engine.fillSkillCastStateForViewer(state, OWNER);
        assertThat(reason(petActor(state.build(), PET), CHILD)).as("宝宝法力 100，没有减耗").isEqualTo(BATTLE_SKILL_BLOCK_MANA);
        for (long other : new long[]{ALLY, ENEMY, SECOND_ENEMY}) {
            assertThat(stateActor(state.build(), other).getSkillBlockReasonsMap()).as("队友和对手不带").isEmpty();
        }
        engine.fillSkillCastStateForViewer(state, 0);
        assertThat(state.getActorsList()).as("观众一律不带，上一位的也清掉")
                .allSatisfy(actor -> assertThat(actor.getSkillBlockReasonsMap()).isEmpty());

        round(engine, Map.of(OWNER, cast(ENEMY, CHILD)));
        assertThat(reason(viewedBy(engine, OWNER, OWNER), CHILD)).as("冷却先于法力").isEqualTo(BATTLE_SKILL_BLOCK_COOLDOWN);
        assertThat(engine.validateAction(OWNER, cast(ENEMY, CHILD))).isEqualTo(ActionChecks.SKILL_COOLDOWN_NOT_READY);
    }

    /** 提交时还没被封，先手的敌人打中后才挂上封物：物理技能复核不过，而普攻同样被封，这一手作废，不降级成普攻。 */
    @Test
    void 回合中途被封物_物理技能作废不降级成普攻() {
        MemoryBattleData data = data();
        // 被打后给自己挂封物：自己施加不是敌对控制，不掷命中，结果确定
        skill(data, LISTENER, 2, 3).addInitEffect(LISTENER);
        effect(data, LISTENER, BattleEffect.CHILDREN).setTriggerEvent(BattleEffect.AFTER_TAKE).setInfiniteDuration(1)
                .setPerRoundLimit(1).addSubBuff(CHILD);
        effect(data, CHILD, BattleEffect.CONTROL).setStateKind(BattleEffect.SEAL_PHYSICAL).setDurationRounds(2);
        classSkill(data, CLASS_STRIKE, 1).setDamageType(1);
        data.setSkillDamage(CLASS_STRIKE, 10);
        CreateBattleRequest.Builder request = request();
        learnPassive(request.getPlayersBuilder(0), LISTENER);
        learnActive(request.getPlayersBuilder(0).setClassId(1), CLASS_STRIKE);
        request.getPlayersBuilder(2).getBaseAttributesBuilder().setSpeed(500);
        TurnBattleEngine engine = TestBattles.start(request, data);

        TurnResultS2C turn = round(engine, Map.of(OWNER, cast(ENEMY, CLASS_STRIKE), ENEMY, action(BATTLE_ACTION_ATTACK, OWNER)));
        assertThat(buff(engine, OWNER, CHILD)).isPresent();
        assertThat(turn.getEventsList()).filteredOn(event -> event.getSourceId() == OWNER).extracting(BattleEventItem::getEventType)
                .doesNotContain(BATTLE_EVENT_SKILL, BATTLE_EVENT_ATTACK, BATTLE_EVENT_DAMAGE);
    }

    // ---- 受无法行动类控制的单位 ----

    @ParameterizedTest
    @ValueSource(ints = {BattleEffect.CONFUSION, BattleEffect.SLEEP, BattleEffect.FREEZE})
    void 受控单位不等待_每个技能都显示受控_提交一律拒收(int stateKind) {
        MemoryBattleData data = data();
        addPassiveControl(data, stateKind);
        CreateBattleRequest.Builder request = request();
        learnPassive(request.getPlayersBuilder(0), LISTENER);
        TurnBattleEngine engine = TestBattles.start(request, data);

        assertThat(engine.buildStateSnapshot().getPendingActorIdsList()).containsExactlyInAnyOrder(ALLY, ENEMY, SECOND_ENEMY);
        BattleActorState owner = viewedBy(engine, OWNER, OWNER);
        assertThat(owner.getSkillBlockReasonsMap()).containsOnlyKeys(owner.getSkillTableIdsList())
                .allSatisfy((skillId, reason) -> assertThat(reason).isEqualTo(BATTLE_SKILL_BLOCK_ACTION_LOCKED));
        assertThat(engine.validateAction(OWNER, cast(ENEMY, STRIKE))).isEqualTo(ActionChecks.SKILL_CANNOT_CAST_IN_STATE);
        assertThat(engine.validateAction(OWNER, action(BATTLE_ACTION_ATTACK, ENEMY))).isEqualTo(ActionChecks.SKILL_CANNOT_CAST_IN_STATE);

        assertThat(engine.submitAction(ALLY, cast(ALLY, IDLE))).isFalse();
        assertThat(engine.submitAction(ENEMY, cast(ENEMY, IDLE))).isFalse();
        assertThat(engine.submitAction(SECOND_ENEMY, cast(SECOND_ENEMY, IDLE))).as("其余三人交齐即可结算").isTrue();
    }

    /** 受控回合没有指令权，不算挂机：不会因为队友被连睡几回合，就让一个人把整队投降了。 */
    @Test
    void 受控回合不计挂机_投降仍要受控队友同意() {
        MemoryBattleData data = data();
        addPassiveControl(data, BattleEffect.SLEEP);
        CreateBattleRequest.Builder request = request();
        learnPassive(request.getPlayersBuilder(0), LISTENER);
        TurnBattleEngine engine = TestBattles.start(request, data);
        for (int round = 1; round < BattleConstants.PVP_SURRENDER_UNLOCK_ROUND; round++) {
            round(engine, Map.of());
        }
        TurnBattleEngine.SurrenderVoteResult vote = engine.submitSurrenderVote(ALLY, true);
        assertThat(vote.errorTip()).isEqualTo(ActionChecks.SUCCESS);
        assertThat(vote.voteState().getActive()).isTrue();
        assertThat(vote.voteState().getRequiredAgrees()).isEqualTo(2);
    }

    // ---- 职业技能与配置化技能共用收尾 ----

    @Test
    void 法攻减益对职业法术与配置化法术一样生效() {
        MemoryBattleData data = data();
        data.addSkill(STRIKE).setDamageType(0);
        classSkill(data, CLASS_BOLT, 1).setAttackMultiplier(1);
        data.setSkillDamage(CLASS_BOLT, 10);
        skill(data, CHILD, 1, 1).addEffect(CHILD);
        effect(data, CHILD, BattleEffect.MODIFIER).setModifierStat(BattleEffect.MAGIC_ATTACK).setRatio(-.5).setDurationRounds(5);
        CreateBattleRequest.Builder request = request();
        learnActive(request.getPlayersBuilder(0).setClassId(1), CLASS_BOLT);
        learnActive(request.getPlayersBuilder(2), CHILD);
        TurnBattleEngine engine = TestBattles.start(request, data);

        long before = singleHit(round(engine, Map.of(OWNER, cast(ENEMY, CLASS_BOLT), ENEMY, cast(OWNER, CHILD)))).getValue();
        assertThat(buff(engine, OWNER, CHILD)).isPresent();
        long after = singleHit(round(engine, Map.of(OWNER, cast(ENEMY, CLASS_BOLT)))).getValue();
        assertThat(after).isLessThan(before);
        assertThat(singleHit(round(engine, Map.of(OWNER, cast(ENEMY, STRIKE)))).getValue()).isEqualTo(after);
    }

    /** 玩家看到的「下一次法术攻击」「主动攻击技」「施放治疗」不分技能是哪一代做的。 */
    @Test
    void 职业技能同样花一次性印记并触发被动() {
        MemoryBattleData data = data();
        classSkill(data, CLASS_BOLT, 1).setAttackMultiplier(1);
        data.setSkillDamage(CLASS_BOLT, 10);
        classSkill(data, CLASS_MEND, 2).setHealMultiplier(1);
        addGrowingListener(data, LISTENER, BattleEffect.AFTER_SKILL);
        addGrowingListener(data, SUPPORT_LISTENER, BattleEffect.AFTER_SUPPORT_CAST);
        addSelfMark(data, CHILD, BattleEffect.NEXT_MAGIC_ATTACK);
        CreateBattleRequest.Builder request = request();
        learnActive(request.getPlayersBuilder(0).setClassId(1), CLASS_BOLT, CLASS_MEND, CHILD);
        learnPassive(request.getPlayersBuilder(0), LISTENER, SUPPORT_LISTENER);
        TurnBattleEngine engine = TestBattles.start(request, data);

        round(engine, Map.of(OWNER, cast(OWNER, CHILD)));
        assertThat(buff(engine, OWNER, CHILD)).isPresent();
        round(engine, Map.of(OWNER, cast(ENEMY, CLASS_BOLT)));
        assertThat(buff(engine, OWNER, CHILD)).as("印记被职业法术花掉").isEmpty();
        assertThat(buff(engine, OWNER, LISTENER).orElseThrow().getStacks()).isEqualTo(1);
        assertThat(buff(engine, OWNER, SUPPORT_LISTENER).orElseThrow().getStacks()).isZero();
        round(engine, Map.of(OWNER, cast(ALLY, CLASS_MEND)));
        assertThat(buff(engine, OWNER, LISTENER).orElseThrow().getStacks()).as("治疗不算攻击技").isEqualTo(1);
        assertThat(buff(engine, OWNER, SUPPORT_LISTENER).orElseThrow().getStacks()).isEqualTo(1);
    }

    @Test
    void 普攻被护盾整段接住也花掉印记() {
        MemoryBattleData data = data();
        addSelfMark(data, MARK, BattleEffect.NEXT_PHYSICAL_ATTACK);
        skill(data, WARD, 1, 3).addEffect(WARD);
        effect(data, WARD, BattleEffect.SHIELD).setFlatValue(100_000).setDurationRounds(5);
        CreateBattleRequest.Builder request = request();
        learnActive(request.getPlayersBuilder(0), MARK);
        learnActive(request.getPlayersBuilder(2), WARD);
        TurnBattleEngine engine = TestBattles.start(request, data);

        round(engine, Map.of(OWNER, cast(OWNER, MARK), ENEMY, cast(ENEMY, WARD)));
        assertThat(buff(engine, OWNER, MARK)).isPresent();
        BattleEventItem hit = singleHit(round(engine, Map.of(OWNER, action(BATTLE_ACTION_ATTACK, ENEMY))));
        assertThat(hit.getValue()).isZero();
        assertThat(hit.getAbsorbed()).isPositive();
        assertThat(buff(engine, OWNER, MARK)).isEmpty();
    }

    // ---- 夹具（C++ skill_trigger_test.cpp 开头的 Data / Request / Round）----

    private static MemoryBattleData data() {
        MemoryBattleData data = new MemoryBattleData();
        skill(data, IDLE, 1, 3).addEffect(IDLE);
        effect(data, IDLE, BattleEffect.MANA);
        skill(data, STRIKE, 1, 1).setDamageType(1).setActionTags(TAG_PHYSICAL).setAttackMultiplier(1).addEffect(STRIKE);
        effect(data, STRIKE, BattleEffect.DAMAGE);
        data.setSkillDamage(STRIKE, 10);
        return data;
    }

    /** 2 对 2，双方都会空技能与一招物理攻击；我方先手。 */
    private static CreateBattleRequest.Builder request() {
        CreateBattleRequest.Builder request = TestBattles.request(85001, 3, 20261117);
        long[] ids = {OWNER, ALLY, ENEMY, SECOND_ENEMY};
        int[] speeds = {300, 290, 100, 90};
        for (int i = 0; i < ids.length; i++) {
            BattlePlayerSnapshot.Builder player = request.addPlayersBuilder().setPlayerId(ids[i]).setTeamIndex(i / 2).setLevel(30)
                    .setMaxHealth(10_000).setMaxMana(1000).setPhysicalAttack(100).setMagicAttack(100);
            player.getBaseAttributesBuilder().setHealth(10_000).setMana(1000).setSpeed(speeds[i]);
            learnActive(player, IDLE, STRIKE);
        }
        return request;
    }

    private static void learnActive(BattlePlayerSnapshot.Builder player, int... skillIds) {
        learnPassive(player, skillIds);
        for (int skillId : skillIds) {
            player.addSkillTableIds(skillId);
        }
    }

    private static void learnPassive(BattlePlayerSnapshot.Builder player, int... skillIds) {
        for (int skillId : skillIds) {
            player.putSkillRanks(skillId, 1);
        }
    }

    /** 配置化技能；abilityKind 1 = 主动、2 = 被动。 */
    private static SkillTable.Builder skill(MemoryBattleData data, int skillId, int abilityKind, int targetTeam) {
        return data.addSkill(skillId).setBattleModel(1).setCasterMask(3).setAbilityKind(abilityKind).setTargetTeam(targetTeam)
                .setMaxTargets(1).setPetMaxTargets(1).setUnlockLevel(1).setMaxRank(10)
                .addSkillType(BattleConstants.SKILL_TYPE_BIT_GENERAL);
    }

    private static SkillTable.Builder classSkill(MemoryBattleData data, int skillId, int targetTeam) {
        return skill(data, skillId, 1, targetTeam).setBattleModel(0).setClassId(1);
    }

    private static BuffTable.Builder effect(MemoryBattleData data, int effectId, int battleOp) {
        return data.addBuff(effectId).setBattleOp(battleOp).setMaxLayer(1);
    }

    /** 开场就挂着、不会过期的控制。 */
    private static void addPassiveControl(MemoryBattleData data, int stateKind) {
        skill(data, LISTENER, 2, 3).addInitEffect(LISTENER);
        effect(data, LISTENER, BattleEffect.CONTROL).setStateKind(stateKind).setInfiniteDuration(1);
    }

    /** 每回合至多触发一次、触发一次叠一层的成长被动。 */
    private static void addGrowingListener(MemoryBattleData data, int skillId, int trigger) {
        skill(data, skillId, 2, 3).addInitEffect(skillId);
        effect(data, skillId, BattleEffect.AURA).setTriggerEvent(trigger).setInfiniteDuration(1).setPerRoundLimit(1)
                .setModifierStat(BattleEffect.OUT_DAMAGE).setRatio(.01).setStackLimit(5);
    }

    /** 给自己挂「下一次攻击 +50%」的一次性印记。 */
    private static void addSelfMark(MemoryBattleData data, int skillId, int modifierStat) {
        skill(data, skillId, 1, 3).addEffect(skillId);
        effect(data, skillId, BattleEffect.MODIFIER).setModifierStat(modifierStat).setRatio(.5).setDurationRounds(5);
    }

    private static BattleAction cast(long targetId, int skillId) {
        return action(BATTLE_ACTION_SKILL, targetId, skillId);
    }

    /** 快照里每个待出手的单位都交指令，没点名的放空技能；引擎必须全收。 */
    private static TurnResultS2C round(TurnBattleEngine engine, Map<Long, BattleAction> actions) {
        for (long actorId : engine.buildStateSnapshot().getPendingActorIdsList()) {
            BattleAction action = actions.getOrDefault(actorId, cast(actorId, IDLE));
            BattleActorState actor = stateActor(engine.buildStateSnapshot(), actorId);
            long owner = actor.getOwnerPlayerId() == 0 ? actorId : actor.getOwnerPlayerId();
            assertThat(engine.validateOwnedAction(owner, actorId, action)).as("单位 %s", actorId).isEqualTo(ActionChecks.SUCCESS);
            engine.submitOwnedAction(owner, actorId, action);
        }
        return engine.resolveCurrentRound();
    }

    private static BattleActorState viewedBy(TurnBattleEngine engine, long viewerId, long actorId) {
        BattleStateS2C.Builder state = engine.buildStateSnapshot().toBuilder();
        engine.fillSkillCastStateForViewer(state, viewerId);
        return stateActor(state.build(), actorId);
    }

    private static eBattleSkillBlockReason reason(BattleActorState actor, int skillId) {
        return actor.getSkillBlockReasonsOrDefault(skillId, BATTLE_SKILL_BLOCK_NONE);
    }

    private static Optional<BattleBuffEntry> buff(TurnBattleEngine engine, long actorId, int buffTableId) {
        return stateActor(engine.buildStateSnapshot(), actorId).getBuffsList().stream()
                .filter(entry -> entry.getBuffTableId() == buffTableId).findFirst();
    }

    /** OWNER 本回合唯一的那一下直接伤害。 */
    private static BattleEventItem singleHit(TurnResultS2C turn) {
        var hits = turn.getEventsList().stream().filter(event -> event.getEventType() == BATTLE_EVENT_DAMAGE
                && event.getSourceId() == OWNER && event.getDamageOrigin() == BattleEffect.DIRECT).toList();
        assertThat(hits).hasSize(1);
        return hits.getFirst();
    }
}
