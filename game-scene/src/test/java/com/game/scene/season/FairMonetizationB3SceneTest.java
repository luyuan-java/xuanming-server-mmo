package com.game.scene.season;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.player.store.state.PlayerState;
import com.game.proto.ExpandBagCapacityRequest;
import com.game.proto.ExpandSavedBuildSlotsRequest;
import com.game.proto.PetListInfo;
import com.game.proto.SaveBattleBuildBookmarkRequest;
import com.game.proto.SavePetSquadPresetRequest;
import com.game.proto.SavePetSquadPresetResponse;
import com.game.proto.SavedBattleBuildBookmarkView;
import com.game.proto.UnlockPetSquadPresetSlotRequest;
import com.game.proto.common.base.CurrencyType;
import com.game.scene.audit.AssetAudit;
import com.game.scene.bag.BagService;
import com.game.scene.battle.BattleFixture;
import com.game.scene.pet.PetService;
import com.game.scene.player.BagType;
import com.game.scene.world.PlayerData;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.Vec3;
import com.game.table.BagErrorTip;
import com.game.table.PetErrorTip;
import com.game.table.SeasonErrorTip;
import com.game.table.SkillTable;
import java.util.List;
import org.junit.jupiter.api.Test;

/** B3 便利扩容（仓库/灵宠编队/战报收藏）+ 横向技能卷宗 8/9 稀世占比守卫。 */
class FairMonetizationB3SceneTest {

    private static ScenePlayer enterPlayer(BattleFixture f, int sessionId, long playerId) {
        f.repo.put(new PlayerData(playerId, 1, 3, 1, "look-" + playerId, 30, f.scene1.configId(),
                new Vec3(5, 5, 0), PlayerState.getDefaultInstance(), "B3测试" + playerId));
        ScenePlayer p = f.reenter(sessionId, playerId, 1, f.scene1);
        f.drain();
        return p;
    }

    @Test
    void 仓库扩容_真实灵石五次扩到300且支持幂等重放() {
        BattleFixture f = new BattleFixture();
        ScenePlayer player = enterPlayer(f, 11, 2001L);

        // 仅给绑定灵石不够买：必须扣真实灵石（CURRENCY_TYPE_DIAMOND=1）
        f.currency.add(player, CurrencyType.CURRENCY_TYPE_BIND_DIAMOND_VALUE, 1000, AssetAudit.Reason.SYSTEM_GRANT);
        int baseCap = Math.max(BagService.WAREHOUSE_DEFAULT_CAPACITY, player.bags().bag(BagType.WAREHOUSE).capacity());
        assertThat(baseCap).isEqualTo(200);

        BagService.ExpandWarehouseOutcome noDiamond = f.bags.expandWarehouseCapacity(player, f.currency,
                ExpandBagCapacityRequest.newBuilder().setClientRequestId(10).setBagType(1)
                        .setExpectedCapacity(200).setExpectedPriceDiamond(60).build());
        assertThat(noDiamond.tip()).isNotZero();

        f.currency.add(player, CurrencyType.CURRENCY_TYPE_DIAMOND_VALUE, 400, AssetAudit.Reason.SYSTEM_GRANT);
        for (int i = 1; i <= 5; i++) {
            int expected = 200 + (i - 1) * 20;
            BagService.ExpandWarehouseOutcome r = f.bags.expandWarehouseCapacity(player, f.currency,
                    ExpandBagCapacityRequest.newBuilder().setClientRequestId(100 + i).setBagType(1)
                            .setExpectedCapacity(expected).setExpectedPriceDiamond(60).build());
            assertThat(r.tip()).isZero();
            assertThat(r.newCapacity()).isEqualTo(200 + i * 20);
        }
        assertThat(player.wallet().balance(CurrencyType.CURRENCY_TYPE_DIAMOND_VALUE)).isEqualTo(100L);

        // 幂等重放第 5 次不重复扣费
        BagService.ExpandWarehouseOutcome replay = f.bags.expandWarehouseCapacity(player, f.currency,
                ExpandBagCapacityRequest.newBuilder().setClientRequestId(105).setBagType(1)
                        .setExpectedCapacity(280).setExpectedPriceDiamond(60).build());
        assertThat(replay.tip()).isZero();
        assertThat(replay.replayed()).isTrue();
        assertThat(player.wallet().balance(CurrencyType.CURRENCY_TYPE_DIAMOND_VALUE)).isEqualTo(100L);

        // 第 6 次触顶 300 -> kBagExpandMaxReached (6018)
        BagService.ExpandWarehouseOutcome maxed = f.bags.expandWarehouseCapacity(player, f.currency,
                ExpandBagCapacityRequest.newBuilder().setClientRequestId(106).setBagType(1)
                        .setExpectedCapacity(300).setExpectedPriceDiamond(60).build());
        assertThat(maxed.tip()).isEqualTo(BagErrorTip.bag_error.kBagExpandMaxReached_VALUE);
    }

    @Test
    void 灵宠编队预设_解锁3到5槽与死亡灵宠自动剪枝() {
        BattleFixture f = new BattleFixture();
        ScenePlayer player = enterPlayer(f, 12, 2002L);
        long pet1 = f.pets.grant(player, 6).petId();
        long pet2 = f.pets.grant(player, 6).petId();

        // 默认 2 槽，写槽 3 拒 kPetSquadSlotLocked (26024)
        SavePetSquadPresetResponse locked = f.pets.saveSquadPreset(player,
                SavePetSquadPresetRequest.newBuilder().setSlotId(3).setTag(1).addPetIds(pet1).build());
        assertThat(locked.getErrorMessage().getId()).isEqualTo(PetErrorTip.pet_error.kPetSquadSlotLocked_VALUE);

        // 解锁 3 个付费槽（3..5 @ 60 真实灵石）
        f.currency.add(player, CurrencyType.CURRENCY_TYPE_DIAMOND_VALUE, 200, AssetAudit.Reason.SYSTEM_GRANT);
        for (int i = 1; i <= 3; i++) {
            int expectedUnlocked = 2 + (i - 1);
            PetService.UnlockSquadSlotOutcome u = f.pets.unlockSquadPresetSlot(player,
                    UnlockPetSquadPresetSlotRequest.newBuilder().setClientRequestId(200 + i)
                            .setExpectedUnlockedSlots(expectedUnlocked).setExpectedPriceDiamond(60).build());
            assertThat(u.response().getErrorMessage().getId()).isZero();
            assertThat(u.response().getUnlockedSlots()).isEqualTo(2 + i);
        }
        assertThat(player.wallet().balance(CurrencyType.CURRENCY_TYPE_DIAMOND_VALUE)).isEqualTo(20L);
        // 再解锁触顶 -> 26025
        PetService.UnlockSquadSlotOutcome cap = f.pets.unlockSquadPresetSlot(player,
                UnlockPetSquadPresetSlotRequest.newBuilder().setClientRequestId(299)
                        .setExpectedUnlockedSlots(5).setExpectedPriceDiamond(60).build());
        assertThat(cap.response().getErrorMessage().getId()).isEqualTo(PetErrorTip.pet_error.kPetSquadMaxSlotsReached_VALUE);
        assertThat(cap.response().getUnlockedSlots()).as("拒绝也带权威槽数与余额").isEqualTo(5);
        assertThat(cap.response().getDiamondBalance()).isEqualTo(20L);

        // 传入未拥有灵宠 ID 拒 kPetNotFound (26000)
        SavePetSquadPresetResponse invalidPet = f.pets.saveSquadPreset(player,
                SavePetSquadPresetRequest.newBuilder().setSlotId(3).setTag(2)
                        .addPetIds(pet1).addPetIds(999_999L).build());
        assertThat(invalidPet.getErrorMessage().getId()).isEqualTo(PetErrorTip.pet_error.kPetNotFound_VALUE);

        // 保存槽 3 合法灵宠 [pet1, pet2]
        SavePetSquadPresetResponse saved = f.pets.saveSquadPreset(player,
                SavePetSquadPresetRequest.newBuilder().setSlotId(3).setTag(2)
                        .addPetIds(pet1).addPetIds(pet2).build());
        assertThat(saved.getErrorMessage().getId()).isZero();
        assertThat(saved.getPets().getSquadPresetsList()).hasSize(1);
        assertThat(saved.getPets().getSquadPresets(0).getPetIdsList()).containsExactly(pet1, pet2);

        // 过户移除 pet2 后再拉列表自动剪枝 pet2
        player.pets().takeTransferred(pet2);
        PetListInfo list = f.pets.buildList(player);
        assertThat(list.getSquadPresetsList()).hasSize(1);
        assertThat(list.getSquadPresets(0).getPetIdsList()).containsExactly(pet1);
    }

    @Test
    void 战报配装收藏扩容12到48与pinReplay_且横向卷宗8和9稀世占比不超10百分比() {
        BattleFixture f = new BattleFixture();
        ScenePlayer player = enterPlayer(f, 13, 2003L);

        f.currency.add(player, CurrencyType.CURRENCY_TYPE_DIAMOND_VALUE, 200, AssetAudit.Reason.SYSTEM_GRANT);
        for (int i = 1; i <= 3; i++) {
            int expected = 12 + (i - 1) * 12;
            SeasonService.ExpandSavedBuildOutcome r = f.season.expandSavedBuildSlots(player,
                    ExpandSavedBuildSlotsRequest.newBuilder().setClientRequestId(300 + i)
                            .setExpectedCapacity(expected).setExpectedPriceDiamond(60).build(),
                    f.clock.epochMillis());
            assertThat(r.response().getErrorMessage().getId()).isZero();
            assertThat(r.response().getNewCapacity()).isEqualTo(12 + i * 12);
            assertThat(r.response().getMaxCapacity()).isEqualTo(48);
            assertThat(r.response().getDiamondBalance()).isEqualTo(200L - i * 60L);
        }
        SeasonService.ExpandSavedBuildOutcome maxed = f.season.expandSavedBuildSlots(player,
                ExpandSavedBuildSlotsRequest.newBuilder().setClientRequestId(399)
                        .setExpectedCapacity(48).setExpectedPriceDiamond(60).build(),
                f.clock.epochMillis());
        assertThat(maxed.response().getErrorMessage().getId())
                .isEqualTo(SeasonErrorTip.season_error.kSeasonBuildBookmarkMaxExpanded_VALUE);

        // 保存 pin_replay=true 书签
        SeasonService.SaveBookmarkOutcome saved = f.season.saveBattleBuildBookmark(player,
                SaveBattleBuildBookmarkRequest.newBuilder()
                        .setBookmark(SavedBattleBuildBookmarkView.newBuilder()
                                .setTitle("精彩残局")
                                .setPinReplay(true)
                                .build())
                        .build(),
                f.clock.epochMillis());
        assertThat(saved.response().getErrorMessage().getId()).isZero();
        assertThat(saved.response().getSaved().getPinReplay()).isTrue();

        // B3-E 横向卷宗 8/9 稀世占比 <= 10%
        List<SkillTable> b3Skills = BattleFixture.CONFIG.skill().all().stream()
                .filter(s -> s.getScrollId() == 8 || s.getScrollId() == 9).toList();
        long rareB3 = b3Skills.stream().filter(s -> s.getRarityTier() == 1).count();
        assertThat(b3Skills).hasSize(11);
        assertThat(rareB3).isEqualTo(1);
        assertThat((double) rareB3 / b3Skills.size()).isLessThanOrEqualTo(0.10);
    }
}
