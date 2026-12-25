package com.game.battle.engine;

import static com.game.proto.eBattleActionType.BATTLE_ACTION_DEFEND;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.proto.BattleActorState;
import com.game.proto.BattlePetSnapshot;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.BattleStateS2C;
import com.game.proto.CreateBattleRequest;
import com.game.proto.eBattleActivityKind;
import com.game.proto.eBattleActorType;
import com.game.proto.eBattleOutcome;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 攻旗局的守方：守旗阵托管快照是成员登记时抓拍的，过期的那部分不带、整局照打（真人快照取自开战这一刻，不合法照旧拒绝）；
 * 一份守旗快照都没有时由灵脉守卫副本模板里的镇守使怪物守阵。移植 C++ {@code GuildWarBattleTest}。
 */
class GuildWarGarrisonBattleEngineTest {

    private static final long ATTACKER = 1001;
    /** 装备效果已对不上、灵宠已交易给进攻方。 */
    private static final long STALE_GUARD = 2001;
    /** 灵宠带技能等级。 */
    private static final long SKILLED_GUARD = 2002;
    /** 与上一名守方登记了同一只灵宠。 */
    private static final long LATE_GUARD = 2003;
    private static final long TRADED_PET = 7001;
    private static final long SKILLED_PET = 7002;
    private static final int PET_SKILL = 9301;

    private final MemoryBattleData data = new MemoryBattleData();

    @BeforeEach
    void setUp() {
        data.addDungeon(1).setRoundLimit(14).setTimeLimit(600).setMaxTeamSize(5);
        data.addPet(12);
        data.addSkill(PET_SKILL).setBattleModel(1).setCasterMask(2).setUnlockLevel(1).setMaxRank(10);
    }

    @Test
    void 旧守旗快照里对不上的装备和灵宠不带_整局照打并逐条告警() {
        TurnBattleEngine engine = TestBattles.start(request(), data);
        BattleStateS2C state = engine.buildStateSnapshot();
        assertThat(TestBattles.stateActor(state, STALE_GUARD).hasEquipmentEffects()).isFalse();
        List<BattleActorState> pets = state.getActorsList().stream()
                .filter(actor -> actor.getActorType() == eBattleActorType.BATTLE_ACTOR_TYPE_PET).toList();
        assertThat(pets).as("同一只灵宠只上场一次").hasSize(2);
        assertThat(TestBattles.petActor(state, TRADED_PET).getOwnerPlayerId()).as("真人快照里的灵宠优先").isEqualTo(ATTACKER);
        BattleActorState skilledPet = TestBattles.petActor(state, SKILLED_PET);
        assertThat(skilledPet.getOwnerPlayerId()).as("守方之间按快照顺序先到先得").isEqualTo(SKILLED_GUARD);
        assertThat(skilledPet.getSkillRanksMap()).containsOnlyKeys(PET_SKILL);
        assertThat(skilledPet.getIsAuto()).as("守方灵宠没有真人出指令，一直托管").isTrue();
        assertThat(engine.garrisonWarnings()).containsExactly(
                "garrison snapshot equipment effects rejected; fighting without them: player_id=2001",
                "garrison snapshot pet skipped: player_id=2001 pet_id=7001 reason=DUPLICATE_PET",
                "garrison snapshot pet skipped: player_id=2003 pet_id=7002 reason=DUPLICATE_PET");
        assertThat(engine.submitAction(ATTACKER, TestBattles.action(BATTLE_ACTION_DEFEND)))
                .as("进攻方交了指令就全员就绪，不等守方的灵宠到超时").isTrue();
    }

    @Test
    void 真人快照里对不上的装备或重复的灵宠照旧拒绝开局() {
        CreateBattleRequest.Builder badEquipment = request();
        addTooManyArtifacts(badEquipment.getPlayersBuilder(0));
        assertThat(rejection(badEquipment)).isEqualTo(InitRejection.INVALID_PLAYER);

        CreateBattleRequest.Builder duplicatePet = request();
        addPet(duplicatePet.getPlayersBuilder(0), TRADED_PET);
        assertThat(rejection(duplicatePet)).isEqualTo(InitRejection.DUPLICATE_PET);
    }

    @Test
    void 决胜煞气从请求里的起算回合起逐回合加层_打满回合判平_没填或回合上限到不了就不启用() {
        TurnBattleEngine engine = TestBattles.start(request(), data);
        assertThat(engine.escalationStartRound()).isEqualTo(12);
        assertThat(engine.setActorAuto(SKILLED_GUARD, false)).as("守方由引擎代打").isEqualTo(ActionChecks.INVALID_PARAMETER);
        for (int round = 1; round <= 14; round++) {
            assertThat(engine.escalationStacks()).as("第 %d 回合", round).isEqualTo(Math.max(0, round - 11));
            assertThat(engine.buildStateSnapshot().getEscalationStepPct()).as("每层幅度").isEqualTo(15);
            assertThat(engine.submitAction(ATTACKER, TestBattles.action(BATTLE_ACTION_DEFEND))).isTrue();
            engine.resolveCurrentRound();
        }
        assertThat(engine.outcome()).isEqualTo(eBattleOutcome.BATTLE_OUTCOME_DRAW);

        CreateBattleRequest.Builder withoutFrenzy = request();
        withoutFrenzy.getActivityContextBuilder().getGuildWarBuilder().clearFrenzyStartRound();
        TurnBattleEngine calm = TestBattles.start(withoutFrenzy, data);
        assertThat(calm.escalationStartRound()).isZero();
        assertThat(calm.buildStateSnapshot().getEscalationStepPct()).isZero();

        data.addDungeon(1).setRoundLimit(11);
        assertThat(TestBattles.start(request(), data).escalationStartRound()).isZero();
    }

    @Test
    void 没有守旗快照时_守方是模板里的镇守使怪物_模板没配怪物组就拒绝开局() {
        int guardian = 401;
        data.addDungeon(guardian).setRoundLimit(14).setTimeLimit(600).setMaxTeamSize(5);
        data.addMonster(guardian).setHealth(7875).setStrength(1525).setArmor(980).setResistance(60).setSpeed(195);
        CreateBattleRequest.Builder request = TestBattles.request(99003, BattleConstants.MATCH_MODE_GUILD_WAR_SIEGE, 445566)
                .setBattleConfigId(guardian);
        request.getActivityContextBuilder().setKind(eBattleActivityKind.BATTLE_ACTIVITY_KIND_GUILD_WAR).getGuildWarBuilder()
                .setWarBattleKind(2).setLeylineId(1).setAttackerGuildId(100);
        addPlayer(request, ATTACKER, 0, false);

        data.setDungeonMonsters(guardian);
        assertThat(rejection(request)).as("不回落成通用野怪").isEqualTo(InitRejection.ONE_SIDED);

        data.setDungeonMonsters(guardian, guardian);
        data.clearBattleRewards();
        BattleStateS2C state = TestBattles.start(request, data).buildStateSnapshot();
        assertThat(state.getActorsList()).filteredOn(actor -> actor.getTeamIndex() == 1).singleElement().satisfies(actor -> {
            assertThat(actor.getActorType()).isEqualTo(eBattleActorType.BATTLE_ACTOR_TYPE_MONSTER);
            assertThat(actor.getMonsterTableId()).isEqualTo(guardian);
            assertThat(actor.getMaxHealth()).isEqualTo(7875);
            assertThat(actor.getCapturePetTableId()).isZero();
        });
    }

    private InitRejection rejection(CreateBattleRequest.Builder request) {
        BattleStart start = TurnBattleEngine.start(request.build(), data);
        assertThat(start).isInstanceOf(BattleStart.Rejected.class);
        return ((BattleStart.Rejected) start).reason();
    }

    private static CreateBattleRequest.Builder request() {
        CreateBattleRequest.Builder request = TestBattles.request(99004, BattleConstants.MATCH_MODE_GUILD_WAR_SIEGE, 990044)
                .setBattleConfigId(1);
        request.getActivityContextBuilder().setKind(eBattleActivityKind.BATTLE_ACTIVITY_KIND_GUILD_WAR).getGuildWarBuilder()
                .setWarBattleKind(2).setLeylineId(2).setAttackerGuildId(100).setDefenderGuildId(200).setFrenzyStartRound(12);
        addPet(addPlayer(request, ATTACKER, 0, false), TRADED_PET);
        BattlePlayerSnapshot.Builder stale = addPlayer(request, STALE_GUARD, 1, true);
        addTooManyArtifacts(stale);
        addPet(stale, TRADED_PET);
        addPet(addPlayer(request, SKILLED_GUARD, 1, true), SKILLED_PET).putSkillRanks(PET_SKILL, 1);
        addPet(addPlayer(request, LATE_GUARD, 1, true), SKILLED_PET);
        return request;
    }

    /** 法宝上限 2 件：带 3 件的装备效果在当前规则下不合法。 */
    private static void addTooManyArtifacts(BattlePlayerSnapshot.Builder player) {
        for (long itemId = 11; itemId <= 13; itemId++) {
            player.getEquipmentEffectsBuilder().addArtifactsBuilder().setItemId(player.getPlayerId() * 100 + itemId).setEffectId(1);
        }
    }

    private static BattlePlayerSnapshot.Builder addPlayer(CreateBattleRequest.Builder request, long id, int team, boolean aiControlled) {
        BattlePlayerSnapshot.Builder player = request.addPlayersBuilder().setPlayerId(id).setTeamIndex(team).setAiControlled(aiControlled)
                .setClassId(1).setLevel(50).setMaxHealth(900_000).setMaxMana(2000);
        player.getBaseAttributesBuilder().setHealth(900_000).setMana(2000).setSpeed(100);
        return player;
    }

    private static BattlePetSnapshot.Builder addPet(BattlePlayerSnapshot.Builder owner, long petId) {
        BattlePetSnapshot.Builder pet = owner.addPetsBuilder().setPetId(petId).setOwnerPlayerId(owner.getPlayerId())
                .setPetTableId(12).setLevel(30).setMaxHealth(5000);
        pet.getBaseAttributesBuilder().setHealth(5000).setSpeed(80);
        return pet;
    }
}
