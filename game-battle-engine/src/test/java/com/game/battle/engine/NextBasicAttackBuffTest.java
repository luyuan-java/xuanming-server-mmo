package com.game.battle.engine;

import static com.game.battle.engine.EngineTestSupport.deterministicBytes;
import static com.game.battle.engine.TestBattles.stateActor;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_ATTACK;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_BUFF_ADD;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_BUFF_REMOVE;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_DAMAGE;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_RESIST;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_SKILL;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.proto.BaseAttributesComp;
import com.game.proto.BattleAction;
import com.game.proto.BattleBuffEntry;
import com.game.proto.BattleEventItem;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.CreateBattleRequest;
import com.game.proto.TurnResultS2C;
import com.game.proto.eBattleActionType;
import com.game.proto.eBattleEventType;
import com.game.proto.eBattleHitKind;
import com.game.table.BuffTable;
import com.game.table.SkillTable;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 「下一次普攻」增益（buff_type 36）：第一段普通普攻落血之前触发并消费，附伤加在暴击之后、防御减半之前，子效果沿用原施加者。
 *
 * <p>逐条移植基线 {@code cpp/tests/turn_battle_engine_test/buff_event_test.cpp}，每个方法上方注明基线用例名；只经公开行动与快照观察，
 * 不注入引擎私有状态。普攻的底数固定：{@code (10 + 100) * 0.25 = 27.5}，单独落血是 28，加 17 点附伤是 45。
 */
class NextBasicAttackBuffTest {

    private static final long HOLDER = 8601;
    private static final long VICTIM = 8602;
    private static final int ARM = 8611;
    private static final int STRIKE = 8612;
    private static final int WAIT = 8613;
    private static final int NEXT_ATTACK = 8621;
    private static final int SELF_CHILD = 8622;
    private static final int TARGET_CHILD = 8623;
    private static final int TARGET_TEAM_ENEMY = 1;
    private static final int TARGET_TEAM_SELF = 3;
    private static final int BUFF_TYPE_INCREASE_DEFENSE = 11;

    private final MemoryBattleData data = new MemoryBattleData();
    private final CreateBattleRequest.Builder request = duel();

    NextBasicAttackBuffTest() {
        fillTables(data);
    }

    private static void fillTables(MemoryBattleData data) {
        addSkill(data, ARM, TARGET_TEAM_SELF).addEffect(NEXT_ATTACK);
        addSkill(data, STRIKE, TARGET_TEAM_ENEMY);
        data.setSkillDamage(STRIKE, 10.0);
        addSkill(data, WAIT, TARGET_TEAM_SELF);
        addPersistentBuff(data, NEXT_ATTACK, BattleConstants.BUFF_TYPE_NEXT_BASIC_ATTACK);
        data.setBuffBonusDamage(NEXT_ATTACK, 17.0);
        addPersistentBuff(data, SELF_CHILD, BUFF_TYPE_INCREASE_DEFENSE);
        addPersistentBuff(data, TARGET_CHILD, BattleConstants.BUFF_TYPE_POISON);
    }

    private static SkillTable.Builder addSkill(MemoryBattleData data, int id, int targetTeam) {
        return data.addSkill(id)
                .setClassId(1)
                .addSkillType(BattleConstants.SKILL_TYPE_BIT_GENERAL)
                .setTargetTeam(targetTeam)
                .setMaxTargets(1)
                .setUnlockLevel(1)
                .setMaxRank(10);
    }

    private static BuffTable.Builder addPersistentBuff(MemoryBattleData data, int id, int buffType) {
        return data.addBuff(id).setBuffType(buffType).setDuration(60.0).setMaxLayer(3);
    }

    private static CreateBattleRequest.Builder duel() {
        CreateBattleRequest.Builder request = CreateBattleRequest.newBuilder()
                .setBattleId(86001).setMatchMode(3).setSeed(20261117);
        for (int side = 0; side < 2; side++) {
            BattlePlayerSnapshot.Builder player = request.addPlayersBuilder()
                    .setPlayerId(side == 0 ? HOLDER : VICTIM)
                    .setTeamIndex(side)
                    .setLevel(30)
                    .setClassId(1)
                    .setMaxHealth(10_000)
                    .setMaxMana(100)
                    .setPhysicalAttack(100)
                    .setMagicAttack(100)
                    .setBaseAttributes(BaseAttributesComp.newBuilder()
                            .setHealth(10_000).setMana(100).setSpeed(side == 0 ? 120 : 60));
            for (int skillId : new int[] {ARM, STRIKE, WAIT}) {
                player.addSkillTableIds(skillId).putSkillRanks(skillId, 1);
            }
        }
        return request;
    }

    private void addSnapshotBuff(int playerIndex, int buffTableId, long buffId, long casterId) {
        request.getPlayersBuilder(playerIndex).addBuffsBuilder()
                .setBuffId(buffId).setBuffTableId(buffTableId).setCasterId(casterId).setLayer(1).setRemainRounds(10);
    }

    private static BattleAction skill(int skillId, long targetId) {
        return TestBattles.action(eBattleActionType.BATTLE_ACTION_SKILL, targetId, skillId);
    }

    private static BattleAction attack(long targetId) {
        return TestBattles.action(eBattleActionType.BATTLE_ACTION_ATTACK, targetId);
    }

    /** 对手只对自己放一个空技能，不产生伤害。 */
    private static TurnResultS2C round(TurnBattleEngine engine, BattleAction holderAction) {
        return round(engine, holderAction, skill(WAIT, VICTIM));
    }

    private static TurnResultS2C round(TurnBattleEngine engine, BattleAction holderAction, BattleAction victimAction) {
        assertThat(engine.validateAction(HOLDER, holderAction)).isEqualTo(ActionChecks.SUCCESS);
        assertThat(engine.validateAction(VICTIM, victimAction)).isEqualTo(ActionChecks.SUCCESS);
        engine.submitAction(HOLDER, holderAction);
        engine.submitAction(VICTIM, victimAction);
        return engine.resolveCurrentRound();
    }

    /** 该单位身上某张表的 buff，没有时返回 null。 */
    private static BattleBuffEntry buffOn(TurnBattleEngine engine, long actorId, int buffTableId) {
        return stateActor(engine.buildStateSnapshot(), actorId).getBuffsList().stream()
                .filter(buff -> buff.getBuffTableId() == buffTableId)
                .findFirst().orElse(null);
    }

    private static List<BattleEventItem> damageFrom(TurnResultS2C result, long sourceId) {
        return result.getEventsList().stream()
                .filter(event -> event.getEventType() == BATTLE_EVENT_DAMAGE && event.getSourceId() == sourceId)
                .toList();
    }

    /** 断言只打出一段伤害并返回它。 */
    private static BattleEventItem onlyHit(TurnResultS2C result, long sourceId) {
        List<BattleEventItem> hits = damageFrom(result, sourceId);
        assertThat(hits).hasSize(1);
        return hits.getFirst();
    }

    private static long buffEvents(TurnResultS2C result, eBattleEventType type, int buffTableId) {
        return result.getEventsList().stream()
                .filter(event -> event.getEventType() == type && event.getBuffTableId() == buffTableId)
                .count();
    }

    // 基线 SelfSkillArmsNextAttackWithoutRunningItsChildren
    @Test
    void 技能挂上时只挂本体_子效果留到触发那一刻() {
        // 真表 19 / 20 只有 5 秒：不足一回合也要留下下一回合的出手机会
        data.addBuff(NEXT_ATTACK).setDuration(5.0).addSubBuff(SELF_CHILD).addTargetSubBuff(TARGET_CHILD);
        TurnBattleEngine engine = TestBattles.start(request, data);

        TurnResultS2C armed = round(engine, skill(ARM, HOLDER));

        assertThat(buffOn(engine, HOLDER, NEXT_ATTACK).getRemainRounds()).isEqualTo(1);
        assertThat(buffOn(engine, HOLDER, SELF_CHILD)).isNull();
        assertThat(buffOn(engine, HOLDER, TARGET_CHILD)).isNull();
        assertThat(buffOn(engine, VICTIM, TARGET_CHILD)).isNull();
        assertThat(buffEvents(armed, BATTLE_EVENT_BUFF_ADD, NEXT_ATTACK)).isEqualTo(1);
        assertThat(buffEvents(armed, BATTLE_EVENT_BUFF_ADD, SELF_CHILD)).isZero();
        assertThat(buffEvents(armed, BATTLE_EVENT_BUFF_ADD, TARGET_CHILD)).isZero();
        assertThat(onlyHit(round(engine, attack(VICTIM)), HOLDER).getValue()).isEqualTo(45);
    }

    // 基线 FirstNormalHitAddsBonusAndChildrenWithOriginalCasterExactlyOnce
    @Test
    void 首段普攻带附伤与子效果_子效果归原施加者_只生效一次() {
        data.addBuff(NEXT_ATTACK).addSubBuff(SELF_CHILD).addTargetSubBuff(TARGET_CHILD);
        addSnapshotBuff(0, NEXT_ATTACK, 100, VICTIM);
        TurnBattleEngine engine = TestBattles.start(request, data);

        TurnResultS2C first = round(engine, attack(VICTIM));

        assertThat(onlyHit(first, HOLDER).getValue()).as("27.5 + 17 = 44.5 → 45").isEqualTo(45);
        assertThat(buffOn(engine, HOLDER, NEXT_ATTACK)).isNull();
        assertThat(buffOn(engine, HOLDER, SELF_CHILD).getCasterId()).isEqualTo(VICTIM);
        assertThat(buffOn(engine, VICTIM, TARGET_CHILD).getCasterId()).isEqualTo(VICTIM);
        assertThat(buffOn(engine, HOLDER, TARGET_CHILD)).isNull();

        // 同一行动的完整因果顺序直接给客户端播放：子效果不能在落血之后补发
        assertThat(first.getEventsList()).extracting(BattleEventItem::getEventType).containsExactly(
                BATTLE_EVENT_ATTACK, BATTLE_EVENT_BUFF_ADD, BATTLE_EVENT_BUFF_ADD, BATTLE_EVENT_BUFF_REMOVE,
                BATTLE_EVENT_DAMAGE, BATTLE_EVENT_SKILL);
        assertThat(first.getEventsList()).extracting(BattleEventItem::getBuffTableId)
                .containsExactly(0, SELF_CHILD, TARGET_CHILD, NEXT_ATTACK, 0, 0);
        int attackGroup = first.getEvents(0).getGroupId();
        assertThat(attackGroup).isNotZero();
        assertThat(first.getEventsList().subList(1, 5)).allSatisfy(event -> {
            assertThat(event.getGroupId()).isEqualTo(attackGroup);
            assertThat(event.getHitIndex()).isZero();
        });
        assertThat(first.getEvents(5).getGroupId()).isNotEqualTo(attackGroup);

        TurnResultS2C second = round(engine, attack(VICTIM));
        assertThat(onlyHit(second, HOLDER).getValue()).isEqualTo(28);
        assertThat(buffEvents(second, BATTLE_EVENT_BUFF_ADD, SELF_CHILD)).isZero();
        assertThat(buffEvents(second, BATTLE_EVENT_BUFF_REMOVE, NEXT_ATTACK)).isZero();
    }

    // 基线 ThirdPartyCasterOwnsChildResistanceAndZeroSourceStaysUnknown：0 = 原施加者能穿透抗毒；1 = 敏感性对照（穿不透）；2 = 来源 0 不猜成持有者
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void 子效果的抗性判定算原施加者的_来源为0就当未知(int variant) {
        long originalCaster = 8603;
        data.addBuff(NEXT_ATTACK).addTargetSubBuff(TARGET_CHILD);
        request.getPlayersBuilder(0).getCombatBuilder().setIgnoreAilmentResist(0);
        request.getPlayersBuilder(1).getCombatBuilder().setResistPoison(100);
        BattlePlayerSnapshot.Builder original = request.getPlayers(0).toBuilder().setPlayerId(originalCaster);
        original.getBaseAttributesBuilder().setSpeed(30);
        original.getCombatBuilder().setIgnoreAilmentResist(variant == 1 ? 0 : 100);
        request.addPlayers(original);
        long source = variant == 2 ? 0 : originalCaster;
        addSnapshotBuff(0, NEXT_ATTACK, 100, source);
        TurnBattleEngine engine = TestBattles.start(request, data);
        assertThat(engine.validateAction(originalCaster, skill(WAIT, originalCaster))).isEqualTo(ActionChecks.SUCCESS);
        engine.submitAction(originalCaster, skill(WAIT, originalCaster));

        TurnResultS2C result = round(engine, attack(VICTIM));

        BattleEventItem hit = onlyHit(result, HOLDER);
        assertThat(hit.getTargetId()).isEqualTo(VICTIM);
        assertThat(hit.getValue()).isEqualTo(45);
        assertThat(damageFrom(result, originalCaster)).isEmpty();
        BattleBuffEntry poison = buffOn(engine, VICTIM, TARGET_CHILD);
        boolean resisted = variant == 1;
        if (resisted) {
            assertThat(poison).isNull();
        } else {
            assertThat(poison.getCasterId()).isEqualTo(source);
        }
        assertThat(buffEvents(result, BATTLE_EVENT_RESIST, TARGET_CHILD)).isEqualTo(resisted ? 1 : 0);
        assertThat(buffEvents(result, BATTLE_EVENT_BUFF_ADD, TARGET_CHILD)).isEqualTo(resisted ? 0 : 1);
        assertThat(result.getEventsList()).filteredOn(event -> event.getBuffTableId() == TARGET_CHILD)
                .allSatisfy(event -> {
                    assertThat(event.getSourceId()).isEqualTo(source);
                    assertThat(event.getTargetId()).isEqualTo(VICTIM);
                });
        assertThat(buffEvents(result, BATTLE_EVENT_BUFF_REMOVE, NEXT_ATTACK)).isEqualTo(1);
    }

    // 基线 OrdinarySkillDoesNotConsumeNextAttack
    @Test
    void 放技能不消费() {
        addSnapshotBuff(0, NEXT_ATTACK, 100, HOLDER);
        TurnBattleEngine engine = TestBattles.start(request, data);

        TurnResultS2C cast = round(engine, skill(STRIKE, VICTIM));
        assertThat(onlyHit(cast, HOLDER).getValue()).isEqualTo(28);
        assertThat(buffOn(engine, HOLDER, NEXT_ATTACK)).isNotNull();
        assertThat(buffEvents(cast, BATTLE_EVENT_BUFF_REMOVE, NEXT_ATTACK)).isZero();
        assertThat(onlyHit(round(engine, attack(VICTIM)), HOLDER).getValue()).isEqualTo(45);
    }

    // 基线 CounterDoesNotConsumeButLaterOrdinaryActionDoes
    @Test
    void 反击不消费_之后自己的普攻才消费() {
        addSnapshotBuff(1, NEXT_ATTACK, 100, VICTIM);
        request.getPlayersBuilder(1).getCombatBuilder().setCounterRate(100);
        TurnBattleEngine engine = TestBattles.start(request, data);

        TurnResultS2C first = round(engine, attack(VICTIM));
        BattleEventItem counter = onlyHit(first, VICTIM);
        assertThat(counter.getHitKind()).isEqualTo(eBattleHitKind.BATTLE_HIT_COUNTER);
        assertThat(counter.getValue()).isEqualTo(28);
        assertThat(buffOn(engine, VICTIM, NEXT_ATTACK)).isNotNull();
        assertThat(buffEvents(first, BATTLE_EVENT_BUFF_REMOVE, NEXT_ATTACK)).isZero();

        BattleEventItem normal = onlyHit(round(engine, skill(WAIT, HOLDER), attack(HOLDER)), VICTIM);
        assertThat(normal.getHitKind()).isEqualTo(eBattleHitKind.BATTLE_HIT_NORMAL);
        assertThat(normal.getValue()).isEqualTo(45);
        assertThat(buffOn(engine, VICTIM, NEXT_ATTACK)).isNull();
    }

    // 基线 TriggerCreatedNextAttackWaitsThroughComboUntilNextOrdinaryAction
    @Test
    void 触发时新挂的下次普攻_本次连击段吃不到_留给下一次出手() {
        int followup = 8631;
        data.addBuff(NEXT_ATTACK).addSubBuff(followup);
        addPersistentBuff(data, followup, BattleConstants.BUFF_TYPE_NEXT_BASIC_ATTACK);
        data.setBuffBonusDamage(followup, 23.0);
        addSnapshotBuff(0, NEXT_ATTACK, 100, HOLDER);
        request.getPlayersBuilder(0).getCombatBuilder().setComboRate(100);
        TurnBattleEngine engine = TestBattles.start(request, data);

        TurnResultS2C first = round(engine, attack(VICTIM));
        List<BattleEventItem> hits = damageFrom(first, HOLDER);
        assertThat(hits).hasSize(1 + BattleConstants.MAX_COMBO_EXTRA_HITS);
        assertThat(hits.getFirst().getValue()).isEqualTo(45);
        assertThat(hits.subList(1, hits.size())).allSatisfy(hit -> {
            assertThat(hit.getHitKind()).isEqualTo(eBattleHitKind.BATTLE_HIT_COMBO);
            assertThat(hit.getValue()).as("27.5 × 50% 向上取整，不吃新产生的 23 点附伤").isEqualTo(14);
        });
        assertThat(buffOn(engine, HOLDER, NEXT_ATTACK)).isNull();
        assertThat(buffOn(engine, HOLDER, followup)).isNotNull();
        assertThat(buffEvents(first, BATTLE_EVENT_BUFF_REMOVE, followup)).isZero();

        TurnResultS2C second = round(engine, attack(VICTIM));
        assertThat(damageFrom(second, HOLDER).getFirst().getValue()).as("27.5 + 23 = 50.5 → 51").isEqualTo(51);
        assertThat(buffEvents(second, BATTLE_EVENT_BUFF_REMOVE, followup)).isEqualTo(1);
    }

    // 基线 TriggerFinishesAfterSelfDispelAndSkipsOtherRemovedPendingBuff
    @Test
    void 子效果把自己驱散也要走完_被一起驱散的另一条不再触发() {
        int other = 8632;
        int dispel = 8633;
        int unexpectedChild = 8634;
        data.addBuff(NEXT_ATTACK).putTag("Armed", true)
                .addSubBuff(dispel).addSubBuff(SELF_CHILD).addTargetSubBuff(TARGET_CHILD);
        addPersistentBuff(data, other, BattleConstants.BUFF_TYPE_NEXT_BASIC_ATTACK)
                .putTag("Armed", true).addSubBuff(unexpectedChild);
        data.setBuffBonusDamage(other, 71.0);
        addPersistentBuff(data, unexpectedChild, BUFF_TYPE_INCREASE_DEFENSE);
        data.addBuff(dispel).setBuffType(BattleConstants.BUFF_TYPE_DISPEL).putDispelTag("Armed", true);
        addSnapshotBuff(0, NEXT_ATTACK, 100, HOLDER);
        addSnapshotBuff(0, other, 101, HOLDER);
        TurnBattleEngine engine = TestBattles.start(request, data);

        TurnResultS2C result = round(engine, attack(VICTIM));

        assertThat(onlyHit(result, HOLDER).getValue()).isEqualTo(45);
        assertThat(buffOn(engine, HOLDER, SELF_CHILD)).isNotNull();
        assertThat(buffOn(engine, VICTIM, TARGET_CHILD)).isNotNull();
        assertThat(buffOn(engine, HOLDER, unexpectedChild)).isNull();
        assertThat(buffEvents(result, BATTLE_EVENT_BUFF_REMOVE, NEXT_ATTACK)).isEqualTo(1);
        assertThat(buffEvents(result, BATTLE_EVENT_BUFF_REMOVE, other)).isEqualTo(1);
    }

    // 基线 OrdinaryStartStopsWhenAChildDispelsItsParent：普通 buff 挂载时，子效果把父条目驱散后，剩下的子效果都不再挂
    @Test
    void 普通增益挂载途中被子效果驱散_剩余子效果不再挂() {
        int dispel = 8635;
        data.addSkill(ARM).clearEffect().addEffect(SELF_CHILD);
        data.addBuff(SELF_CHILD).putTag("TransientParent", true)
                .addSubBuff(dispel).addSubBuff(NEXT_ATTACK).addTargetSubBuff(TARGET_CHILD);
        data.addBuff(dispel).setBuffType(BattleConstants.BUFF_TYPE_DISPEL).putDispelTag("TransientParent", true);
        TurnBattleEngine engine = TestBattles.start(request, data);

        TurnResultS2C result = round(engine, skill(ARM, HOLDER));

        assertThat(buffOn(engine, HOLDER, SELF_CHILD)).isNull();
        assertThat(buffOn(engine, HOLDER, NEXT_ATTACK)).isNull();
        assertThat(buffOn(engine, HOLDER, TARGET_CHILD)).isNull();
        assertThat(buffEvents(result, BATTLE_EVENT_BUFF_ADD, NEXT_ATTACK)).isZero();
        assertThat(buffEvents(result, BATTLE_EVENT_BUFF_REMOVE, SELF_CHILD)).isEqualTo(1);
    }

    // 基线 TriggerChildrenUseNormalImmunityAndDispelRules
    @Test
    void 子效果照常受免疫与驱散约束() {
        int immunity = 8636;
        int dispel = 8637;
        data.addBuff(NEXT_ATTACK).addSubBuff(dispel).addTargetSubBuff(TARGET_CHILD);
        data.addBuff(TARGET_CHILD).putTag("Toxin", true);
        data.addBuff(SELF_CHILD).putTag("OldBuff", true);
        addPersistentBuff(data, immunity, BattleConstants.BUFF_TYPE_IMMUNITY).putImmuneTag("Toxin", true);
        data.addBuff(dispel).setBuffType(BattleConstants.BUFF_TYPE_DISPEL).putDispelTag("OldBuff", true);
        addSnapshotBuff(0, NEXT_ATTACK, 100, HOLDER);
        addSnapshotBuff(0, SELF_CHILD, 101, HOLDER);
        addSnapshotBuff(1, immunity, 102, VICTIM);
        TurnBattleEngine engine = TestBattles.start(request, data);

        TurnResultS2C result = round(engine, attack(VICTIM));

        assertThat(buffOn(engine, HOLDER, SELF_CHILD)).isNull();
        assertThat(buffOn(engine, VICTIM, TARGET_CHILD)).isNull();
        assertThat(buffOn(engine, VICTIM, immunity)).isNotNull();
        assertThat(buffEvents(result, BATTLE_EVENT_BUFF_REMOVE, SELF_CHILD)).isEqualTo(1);
        assertThat(buffEvents(result, BATTLE_EVENT_BUFF_ADD, TARGET_CHILD)).isZero();
        assertThat(onlyHit(result, HOLDER).getValue()).isEqualTo(45);
    }

    // 基线 SameCasterRefreshKeepsOneInstanceAndDoesNotMultiplyBonusByLayers：自环只刷新当前实例，随后仍被消费
    @Test
    void 同一施加者重复挂只刷新一条_附伤不按层数翻倍() {
        data.addBuff(NEXT_ATTACK).setDuration(5.0).addSubBuff(NEXT_ATTACK);
        TurnBattleEngine engine = TestBattles.start(request, data);
        round(engine, skill(ARM, HOLDER));
        BattleBuffEntry first = buffOn(engine, HOLDER, NEXT_ATTACK);
        assertThat(first.getRemainRounds()).isEqualTo(1);

        TurnResultS2C refreshed = round(engine, skill(ARM, HOLDER));
        BattleBuffEntry second = buffOn(engine, HOLDER, NEXT_ATTACK);
        assertThat(second.getBuffId()).isEqualTo(first.getBuffId());
        assertThat(second.getLayer()).isEqualTo(2);
        assertThat(second.getRemainRounds()).isEqualTo(1);
        assertThat(buffEvents(refreshed, BATTLE_EVENT_BUFF_ADD, NEXT_ATTACK)).isEqualTo(1);

        TurnResultS2C result = round(engine, attack(VICTIM));
        assertThat(onlyHit(result, HOLDER).getValue()).isEqualTo(45);
        assertThat(buffEvents(result, BATTLE_EVENT_BUFF_ADD, NEXT_ATTACK)).isEqualTo(1);
        assertThat(buffEvents(result, BATTLE_EVENT_BUFF_REMOVE, NEXT_ATTACK)).isEqualTo(1);
        assertThat(buffOn(engine, HOLDER, NEXT_ATTACK)).isNull();
    }

    // 基线 ShortTriggerExpiresAfterOneCompleteUnspentRound
    @Test
    void 短时长的没用掉_过完一个完整回合就到期() {
        data.addBuff(NEXT_ATTACK).setDuration(5.0);
        TurnBattleEngine engine = TestBattles.start(request, data);
        TurnResultS2C created = round(engine, skill(ARM, HOLDER));
        assertThat(buffEvents(created, BATTLE_EVENT_BUFF_REMOVE, NEXT_ATTACK)).isZero();
        assertThat(buffOn(engine, HOLDER, NEXT_ATTACK)).isNotNull();

        TurnResultS2C waited = round(engine, skill(WAIT, HOLDER));
        assertThat(buffEvents(waited, BATTLE_EVENT_BUFF_REMOVE, NEXT_ATTACK)).isEqualTo(1);
        assertThat(buffOn(engine, HOLDER, NEXT_ATTACK)).isNull();
        assertThat(onlyHit(round(engine, attack(VICTIM)), HOLDER).getValue()).isEqualTo(28);
    }

    // 基线 ChildDispelAndRecreateCycleLeavesNewInstanceForNextAction
    @Test
    void 子效果先驱散再重建_新的一条留给下一次出手_循环到此为止() {
        int bridge = 8639;
        data.addBuff(NEXT_ATTACK).putTag("Armed", true).addSubBuff(bridge);
        addPersistentBuff(data, bridge, BUFF_TYPE_INCREASE_DEFENSE).putDispelTag("Armed", true).addSubBuff(NEXT_ATTACK);
        addSnapshotBuff(0, NEXT_ATTACK, 100, HOLDER);
        TurnBattleEngine engine = TestBattles.start(request, data);

        TurnResultS2C first = round(engine, attack(VICTIM));
        assertThat(onlyHit(first, HOLDER).getValue()).isEqualTo(45);
        assertThat(buffEvents(first, BATTLE_EVENT_BUFF_REMOVE, NEXT_ATTACK)).isEqualTo(1);
        assertThat(buffEvents(first, BATTLE_EVENT_BUFF_ADD, NEXT_ATTACK)).isEqualTo(1);
        assertThat(buffOn(engine, HOLDER, NEXT_ATTACK).getBuffId()).isNotEqualTo(100);
        assertThat(buffOn(engine, HOLDER, bridge)).isNotNull();

        // 第二次先驱散这一条，再刷新已在身上的桥接 buff；刷新不重跑它的子效果，循环止步
        TurnResultS2C second = round(engine, attack(VICTIM));
        assertThat(onlyHit(second, HOLDER).getValue()).isEqualTo(45);
        assertThat(buffEvents(second, BATTLE_EVENT_BUFF_REMOVE, NEXT_ATTACK)).isEqualTo(1);
        assertThat(buffEvents(second, BATTLE_EVENT_BUFF_ADD, NEXT_ATTACK)).isZero();
        assertThat(buffOn(engine, HOLDER, NEXT_ATTACK)).isNull();
    }

    // 基线 UnusedTriggerConfigurationDoesNotChangeOrdinaryEventStream
    @Test
    void 没人身上有它时_改配置不影响事件流() {
        MemoryBattleData changedData = new MemoryBattleData();
        fillTables(changedData);
        changedData.setBuffBonusDamage(NEXT_ATTACK, Double.MAX_VALUE);
        changedData.addBuff(NEXT_ATTACK).addSubBuff(TARGET_CHILD);
        TurnBattleEngine baseline = TestBattles.start(request, data);
        TurnBattleEngine changed = TestBattles.start(request, changedData);
        for (int i = 0; i < 3; i++) {
            TurnResultS2C expected = round(baseline, attack(VICTIM), attack(HOLDER));
            assertThat(deterministicBytes(round(changed, attack(VICTIM), attack(HOLDER)))).isEqualTo(deterministicBytes(expected));
            assertThat(deterministicBytes(changed.buildStateSnapshot())).isEqualTo(deterministicBytes(baseline.buildStateSnapshot()));
        }
    }

    // 基线 InvalidBonusValuesPreserveBaseDamageAndStillConsumeTrigger
    @ParameterizedTest
    @ValueSource(doubles = {0.0, -17.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY})
    void 附伤值非法时只打底数_照样消费(double bonus) {
        data.setBuffBonusDamage(NEXT_ATTACK, bonus);
        addSnapshotBuff(0, NEXT_ATTACK, 100, HOLDER);
        TurnBattleEngine engine = TestBattles.start(request, data);

        TurnResultS2C result = round(engine, attack(VICTIM));

        assertThat(onlyHit(result, HOLDER).getValue()).isEqualTo(28);
        assertThat(buffEvents(result, BATTLE_EVENT_BUFF_REMOVE, NEXT_ATTACK)).isEqualTo(1);
        assertThat(buffOn(engine, HOLDER, NEXT_ATTACK)).isNull();
    }

    // 基线 MultipleLargeFiniteBonusesSaturateInsteadOfBecomingZeroDamage
    @Test
    void 两份极大附伤相加饱和_不会溢成零伤害() {
        int other = 8638;
        addPersistentBuff(data, other, BattleConstants.BUFF_TYPE_NEXT_BASIC_ATTACK);
        data.setBuffBonusDamage(NEXT_ATTACK, Double.MAX_VALUE);
        data.setBuffBonusDamage(other, Double.MAX_VALUE);
        addSnapshotBuff(0, NEXT_ATTACK, 100, HOLDER);
        addSnapshotBuff(0, other, 101, HOLDER);
        TurnBattleEngine engine = TestBattles.start(request, data);

        TurnResultS2C result = round(engine, attack(VICTIM));

        BattleEventItem hit = onlyHit(result, HOLDER);
        assertThat(hit.getValue()).isEqualTo(10_000);
        assertThat(hit.getTargetHealthAfter()).isZero();
        assertThat(buffEvents(result, BATTLE_EVENT_BUFF_REMOVE, NEXT_ATTACK)).isEqualTo(1);
        assertThat(buffEvents(result, BATTLE_EVENT_BUFF_REMOVE, other)).isEqualTo(1);
    }

    // 基线 SeededTriggerComboAndCounterSequenceIsDeterministic
    @Test
    void 同种子下触发_连击_反击序列逐字节一致() {
        data.addBuff(NEXT_ATTACK).addSubBuff(SELF_CHILD).addTargetSubBuff(TARGET_CHILD);
        addSnapshotBuff(0, NEXT_ATTACK, 100, HOLDER);
        request.getPlayersBuilder(0).getCombatBuilder().setComboRate(50);
        request.getPlayersBuilder(1).getCombatBuilder().setCounterRate(50);
        TurnBattleEngine left = TestBattles.start(request, data);
        TurnBattleEngine right = TestBattles.start(request, data);
        for (int i = 0; i < 3; i++) {
            TurnResultS2C expected = round(left, attack(VICTIM));
            assertThat(deterministicBytes(round(right, attack(VICTIM)))).isEqualTo(deterministicBytes(expected));
            assertThat(deterministicBytes(right.buildStateSnapshot())).isEqualTo(deterministicBytes(left.buildStateSnapshot()));
        }
    }

    // 基线 BonusIsAddedAfterCriticalAndBeforeDefendReduction
    @Test
    void 附伤加在暴击之后_防御减半之前() {
        addSnapshotBuff(0, NEXT_ATTACK, 100, HOLDER);
        request.getPlayersBuilder(0).getCombatBuilder().setPhysicalCritRate(100);
        request.getPlayersBuilder(1).getBaseAttributesBuilder().setSpeed(240);
        TurnBattleEngine engine = TestBattles.start(request, data);

        BattleEventItem hit = onlyHit(
                round(engine, attack(VICTIM), TestBattles.action(eBattleActionType.BATTLE_ACTION_DEFEND)), HOLDER);
        assertThat(hit.getIsCritical()).isTrue();
        assertThat(hit.getValue()).as("(27.5 × 2 + 17) ÷ 2 = 36").isEqualTo(36);
    }
}
