package com.game.scene.battle;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.player.store.state.PetEntry;
import com.game.player.store.state.PetState;
import com.game.player.store.state.PlayerState;
import com.game.proto.BattlePetSnapshot;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.BattleRouting;
import com.game.proto.BattleSettlementData;
import com.game.proto.RankedMatchContext;
import com.game.proto.RankedMemberLoadout;
import com.game.proto.RankedPresetSelection;
import com.game.proto.eBattleOutcome;
import com.game.proto.match.MatchMode;
import com.game.scene.equip.EquipmentCraftService;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.WorldTestAccess;
import com.game.table.CommonErrorTip.common_error;
import com.game.table.ConfigTables;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 论剑排位 V1 场景侧规则测试（新人 vs 高付费同预设一致、零宠物临时宝宝、每日材料额度上限与参与门禁）。 */
class RankedPresetRulesTest {

    private static ConfigTables configTables;
    private static SceneBattleTables sceneBattleTables;

    private static final BattleRouting ROUTING = BattleRouting.newBuilder()
            .setSessionId(1).setGateNodeId(1).setGateInstanceId("g1")
            .setSceneNodeId(1).setSceneInstanceId("s1").setZoneId(1).build();

    @BeforeAll
    static void loadTables() {
        configTables = ConfigTables.load(Path.of("../config-data/tables"));
        sceneBattleTables = SceneBattleTables.from(configTables);
    }

    @Test
    void 排位配表校验通过且规范指纹为64位小写Hex() {
        assertThat(sceneBattleTables.ranked()).isNotNull();
        assertThat(sceneBattleTables.ranked().isValid()).isTrue();
        String fp = sceneBattleTables.ranked().configFingerprint();
        assertThat(fp).matches("[0-9a-f]{64}");
        assertThat(RankedPresetRules.computeConfigFingerprint(configTables)).isEqualTo(fp);
    }

    @Test
    void 新人零宠残血账号与高付费满级有宠账号选同预设数值与技能完全一致() {
        // 新人：1 级、零宠物、场外残血 1
        ScenePlayer newbie = WorldTestAccess.player(10001L, 1, 1, "新人", 1, List.of(), "acc1",
                PlayerState.getDefaultInstance());
        newbie.attributes().setHealth(1);
        newbie.attributes().setMana(0);

        // 老号：85 级、跨职业、满血、有出战宝宝
        PlayerState vetState = PlayerState.newBuilder()
                .setPets(PetState.newBuilder()
                        .setActivePetId(88001L)
                        .addPets(PetEntry.newBuilder()
                                .setPetId(88001L)
                                .setPetTableId(6)
                                .setLevel(85)
                                .setName("高配灵宠")
                                .setHealth(9999)
                                .setMana(5000)))
                .build();
        ScenePlayer veteran = WorldTestAccess.player(10002L, 3, 85, "老号", 2, List.of(), "acc2", vetState);

        RankedMatchContext ctx = context(101, 201, 10001L, 10002L);
        BattlePlayerSnapshot ns = accepted(newbie, ctx, 1);
        BattlePlayerSnapshot vs = accepted(veteran, ctx, 1);

        // 六项派生、参考职业、等级、技能等级、动作候选、装备/道具零泄露完全一致
        assertThat(ns.getClassId()).isEqualTo(1).isEqualTo(vs.getClassId());
        assertThat(ns.getLevel()).isEqualTo(30).isEqualTo(vs.getLevel());
        assertThat(ns.getMaxHealth()).isEqualTo(vs.getMaxHealth()).isPositive();
        assertThat(ns.getMaxMana()).isEqualTo(vs.getMaxMana());
        assertThat(ns.getPhysicalAttack()).isEqualTo(vs.getPhysicalAttack()).isPositive();
        assertThat(ns.getMagicAttack()).isEqualTo(vs.getMagicAttack()).isPositive();
        assertThat(ns.getDefense()).isEqualTo(vs.getDefense()).isPositive();
        assertThat(ns.getBaseAttributes()).isEqualTo(vs.getBaseAttributes());
        assertThat(ns.getSkillRanksMap()).isEqualTo(vs.getSkillRanksMap());
        assertThat(ns.getSkillTableIdsList()).isEqualTo(vs.getSkillTableIdsList());
        assertThat(ns.hasEquipmentEffects()).isFalse();
        assertThat(vs.hasEquipmentEffects()).isFalse();
        assertThat(ns.getItemsList()).isEmpty();
        assertThat(vs.getItemsList()).isEmpty();
        assertThat(ns.getPetCaptureSlots()).isZero();
        assertThat(vs.getPetCaptureSlots()).isZero();

        // 宝宝数值、词条、技能完全一致；零宠物用默认外观，有出战宝宝保留外观名但仍是临时竞技宝宝
        assertThat(ns.getPetsCount()).isEqualTo(1);
        assertThat(vs.getPetsCount()).isEqualTo(1);
        BattlePetSnapshot np = ns.getPets(0);
        BattlePetSnapshot vp = vs.getPets(0);
        assertThat(np.getPetId()).isZero();
        assertThat(vp.getPetId()).isZero();
        assertThat(np.getCompetitiveTemporary()).isTrue();
        assertThat(vp.getCompetitiveTemporary()).isTrue();
        assertThat(np.getCombatPetTableId()).isEqualTo(vp.getCombatPetTableId());
        assertThat(np.getMaxHealth()).isEqualTo(vp.getMaxHealth());
        assertThat(np.getMaxMana()).isEqualTo(vp.getMaxMana());
        assertThat(np.getPhysicalAttack()).isEqualTo(vp.getPhysicalAttack());
        assertThat(np.getMagicAttack()).isEqualTo(vp.getMagicAttack());
        assertThat(np.getDefense()).isEqualTo(vp.getDefense());
        assertThat(np.getBaseAttributes()).isEqualTo(vp.getBaseAttributes());
        assertThat(np.getPetCultivation()).isEqualTo(vp.getPetCultivation());
        assertThat(np.getSkillRanksMap()).isEqualTo(vp.getSkillRanksMap());
        assertThat(np.getSkillTableIdsList()).isEqualTo(vp.getSkillTableIdsList());
        assertThat(np.getPetTableId()).isEqualTo(np.getCombatPetTableId());
        assertThat(np.getPetName()).as("默认外观的临时宝宝不发中文种类名，引擎按种类号下发令牌").isEmpty();
        assertThat(vp.getPetName()).isEqualTo("高配灵宠");

        // 出战宝宝没起过名：外观照用、名字留空
        veteran.pets().find(88001L).rename("");
        assertThat(accepted(veteran, ctx, 1).getPets(0).getPetTableId()).isEqualTo(6);
        assertThat(accepted(veteran, ctx, 1).getPets(0).getPetName()).isEmpty();
    }

    /** 失败分支与错误码（C++ {@code BuildCompetitiveBattleSnapshot}）：版本与预设是请求问题，指纹不一致是两边配表不同步。 */
    @Test
    void 规则版本_配表指纹_预设不符各回各的码_不替玩家挑默认预设() {
        ScenePlayer player = WorldTestAccess.player(10001L, 1, 1, "新人", 1, List.of(), "acc1",
                PlayerState.getDefaultInstance());
        RankedMatchContext ctx = context(101, 201, 10001L);

        assertThat(build(player, ctx.toBuilder().setRuleVersion(0).build(), 1).tip())
                .as("版本填 0 也不放行").isEqualTo(common_error.kInvalidParameter_VALUE);
        assertThat(build(player, ctx.toBuilder().setConfigFingerprint("0000").build(), 1).tip())
                .isEqualTo(common_error.kFeatureUnavailable_VALUE);
        assertThat(build(player, ctx.toBuilder().clearMembers().build(), 1).tip())
                .as("名单里没有本人").isEqualTo(common_error.kInvalidParameter_VALUE);
        assertThat(build(player, context(201, 101, 10001L), 1).tip())
                .as("人物与宝宝预设填反").isEqualTo(common_error.kInvalidParameter_VALUE);
        assertThat(build(player, context(101, 0, 10001L), 1).tip())
                .as("没开放无宠时宝宝预设必填").isEqualTo(common_error.kInvalidParameter_VALUE);
        assertThat(RankedPresetRules.buildCompetitiveSnapshot(player, sceneBattleTables, context(101, 0, 10001L), 1,
                ROUTING, 1_700_000_000L, true).snapshot().getPetsList()).as("残局与克隆局允许无宠").isEmpty();
    }

    /** 守心（103）与护主（203）只在每侧 3 人及以上的对人局提供；打怪（人数传 0）不限。 */
    @Test
    void 支援预设按每侧人数开放_打怪不限() {
        ScenePlayer player = WorldTestAccess.player(10001L, 1, 1, "新人", 1, List.of(), "acc1",
                PlayerState.getDefaultInstance());
        for (RankedMatchContext ctx : List.of(context(103, 201, 10001L), context(101, 203, 10001L))) {
            assertThat(build(player, ctx, 1).tip()).isEqualTo(common_error.kInvalidParameter_VALUE);
            accepted(player, ctx, 3);
            accepted(player, ctx, 5);
            accepted(player, ctx, 0);
        }
    }

    private static RankedMatchContext context(int characterPresetId, int petPresetId, long... playerIds) {
        RankedMatchContext.Builder ctx = RankedMatchContext.newBuilder()
                .setRuleVersion(sceneBattleTables.ranked().rule().getRuleVersion())
                .setConfigFingerprint(sceneBattleTables.ranked().configFingerprint())
                .setUseFreePreset(true);
        for (long playerId : playerIds) {
            ctx.addMembers(RankedMemberLoadout.newBuilder().setPlayerId(playerId)
                    .setPresets(RankedPresetSelection.newBuilder()
                            .setCharacterPresetId(characterPresetId).setPetPresetId(petPresetId)));
        }
        return ctx.build();
    }

    private static RankedPresetRules.CompetitiveSnapshot build(ScenePlayer player, RankedMatchContext ctx, int pvpTeamSize) {
        return RankedPresetRules.buildCompetitiveSnapshot(
                player, sceneBattleTables, ctx, pvpTeamSize, ROUTING, 1_700_000_000L, false);
    }

    private static BattlePlayerSnapshot accepted(ScenePlayer player, RankedMatchContext ctx, int pvpTeamSize) {
        RankedPresetRules.CompetitiveSnapshot built = build(player, ctx, pvpTeamSize);
        assertThat(built.tip()).isZero();
        return built.snapshot();
    }

    @Test
    void 排位材料额度校验参与门禁与两阶段防挂机规则() {
        ScenePlayer player = WorldTestAccess.player(10003L, 1, 30, "试玩", 1, List.of(), "acc3",
                PlayerState.getDefaultInstance());
        long nowMs = 1_730_000_000_000L;

        // 1. 排位未参与(participated=false)不给材料额度，且标 pvpLossIneligible=true
        BattleSettlementData absent = BattleSettlementData.newBuilder()
                .setBattleId(1L).setPlayerId(10003L).setMatchMode(MatchMode.MATCH_MODE_PVP_TEAM_VALUE)
                .setOutcome(eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN).setPlayerTeamIndex(0).setTotalRounds(3)
                .setManualActionRounds(2).setEffectiveCombatContribution(true)
                .setCompetitiveRanked(true).setSeasonId(1).setParticipated(false).build();
        var absentDelta = EquipmentCraftService.creditBattleMaterialRewardDelta(player, absent, nowMs);
        assertThat(absentDelta.totalUnitsAdded()).isZero();
        assertThat(absentDelta.pvpLossIneligible()).isTrue();

        // 2. 两场合格普通 PVE 胜局在阶段一（660 总池，无日限）各计 +10（含 1 可交易）
        BattleSettlementData pveWin = BattleSettlementData.newBuilder()
                .setBattleId(2L).setPlayerId(10003L).setMatchMode(MatchMode.MATCH_MODE_PVE_SOLO_VALUE)
                .setOutcome(eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN).setPlayerTeamIndex(0).setTotalRounds(3).build();
        assertThat(EquipmentCraftService.creditBattleMaterialReward(player, pveWin, nowMs)).isEqualTo(10);
        assertThat(EquipmentCraftService.creditBattleMaterialReward(player, pveWin.toBuilder().setBattleId(3L).build(), nowMs)).isEqualTo(10);

        // 3. 达标有效参与的排位败局计 +10 全绑定（不扣日限，共 30）；不达防挂机门槛的排位败局 +0
        BattleSettlementData rankedValid = absent.toBuilder().setBattleId(4L).setParticipated(true).build();
        var rankedDelta = EquipmentCraftService.creditBattleMaterialRewardDelta(player, rankedValid, nowMs);
        assertThat(rankedDelta.totalUnitsAdded()).isEqualTo(10);
        assertThat(rankedDelta.tradableUnitsAdded()).isZero();
        assertThat(rankedDelta.pvpLossIneligible()).isFalse();
        assertThat(player.clientRequestLedger().materialReward().getAvailableUnits()).isEqualTo(30L);
        assertThat(player.clientRequestLedger().materialReward().getAvailableTradableUnits()).isZero();
    }
}
