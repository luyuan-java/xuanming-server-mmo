package com.game.scene.equip;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.localization.ServerTextIds;
import com.game.player.store.state.PlayerEquipLoadoutState;
import com.game.proto.EquipLoadoutSchemeInfo;
import com.game.proto.EquipLoadoutSlotBinding;
import com.game.proto.EquipLoadoutSlotStatus;
import com.game.proto.EquipLoadoutSlotView;
import com.game.proto.EquipLoadoutSnapshot;
import com.game.proto.GetEquipLoadoutsRequest;
import com.game.proto.GetEquipLoadoutsResponse;
import com.game.proto.SaveEquipLoadoutRequest;
import com.game.proto.SaveEquipLoadoutResponse;
import com.game.proto.SwitchEquipLoadoutRequest;
import com.game.proto.SwitchEquipLoadoutResponse;
import com.game.proto.UnlockEquipLoadoutRequest;
import com.game.proto.UnlockEquipLoadoutResponse;
import com.game.scene.audit.AssetAudit.Reason;
import com.game.scene.battle.BattleFixture;
import com.game.scene.pet.PetService;
import com.game.scene.player.Bag;
import com.game.scene.player.BagItem;
import com.game.scene.player.BagType;
import com.game.scene.player.Wallet;
import com.game.scene.testing.Contracts;
import com.game.scene.world.ScenePlayer;
import com.game.table.CommonErrorTip.common_error;
import com.game.table.EquipErrorTip.equip_error;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** 装备流派方案 536–539；对照 mmorpg {@code player_equip_loadout.cpp} 与 {@code equip_loadout_rules.h}。 */
class EquipLoadoutTest {

    private static final String BAG = "SceneBagClientPlayer";
    private static final int SWITCH = Contracts.REGISTRY.requireId(BAG, "SwitchEquipLoadout");
    private static final int PANEL = Contracts.REGISTRY.requireId("SceneAttributeClientPlayer", "NotifyAttributePanelChanged");
    private static final int PETS = Contracts.REGISTRY.requireId("ScenePetClientPlayer", "NotifyPetListChanged");
    private static final int INVALID_PARAMETER = common_error.kInvalidParameter_VALUE;
    private static final int SLOT_UNAVAILABLE = equip_error.kEquipLoadoutSlotUnavailable_VALUE;

    private final BattleFixture f = new BattleFixture();
    private final ScenePlayer player = f.enter(11, 6401);
    private int requests;

    private record Refusal(SaveEquipLoadoutRequest.Builder request, int tip) { }

    @Test
    void 满包整套换装_旧件落进同槽新件腾出的格子_同号重发不再换() {
        List<Long> first = new ArrayList<>(), second = new ArrayList<>();
        for (int config : new int[] {1101, 1201, 1301, 1401, 3201, 3201, 3301, 3302}) first.add(wear(config));
        for (int config : new int[] {3101, 3102, 3103, 3104, 3201, 3201, 3303, 3304}) second.add(give(config));
        assertThat(save(saving(1, 1).setCaptureCurrentEquipped(true)).getErrorMessage().getId()).isZero();
        SaveEquipLoadoutRequest.Builder byHand = saving(2, 2).setName("控场").setRoleTag(2);
        for (int i = 0; i < 8; i++) byHand.addSlots(bind(3 + i, second.get(i)));
        SaveEquipLoadoutResponse saved = save(byHand);
        assertThat(saved.getErrorMessage().getId()).isZero();
        assertThat(saved.getSnapshot().getStateVersion()).isEqualTo(3);
        assertThat(saved.getSnapshot().getSchemes(0).getSlotsList()).extracting(EquipLoadoutSlotView::getStatus)
                .containsOnly(EquipLoadoutSlotStatus.EQUIP_LOADOUT_SLOT_EQUIPPED);
        assertThat(saved.getSnapshot().getSchemes(1).getSlotsList()).extracting(EquipLoadoutSlotView::getStatus)
                .containsOnly(EquipLoadoutSlotStatus.EQUIP_LOADOUT_SLOT_IN_BAG);
        while (inventory().freeCells() > 0) give(1101);
        List<Integer> cells = second.stream().map(guid -> inventory().item(guid).slot()).toList();

        SwitchEquipLoadoutRequest request = switching(2, 3).build();
        f.sink.clear();
        SwitchEquipLoadoutResponse done = switchTo(request);
        assertThat(done.getErrorMessage().getId()).isZero();
        assertThat(done.getMissingSlotsList()).isEmpty();
        assertThat(done.getSnapshot().getActiveSchemeId()).isEqualTo(2);
        assertThat(done.getSnapshot().getStateVersion()).isEqualTo(4);
        assertThat(worn().values()).containsExactlyElementsOf(second);
        assertThat(first.stream().map(guid -> inventory().item(guid).slot()).toList()).isEqualTo(cells);
        assertThat(inventory().freeCells()).isZero();
        assertThat(f.messageIds(player)).as("没换灵宠就只推面板，应答在最后").containsExactly(PANEL, SWITCH);

        f.sink.clear();
        SwitchEquipLoadoutResponse replay = switchTo(request);
        assertThat(replay.getReplayed()).isTrue();
        assertThat(replay.getErrorMessage().getId()).isZero();
        assertThat(replay.getBag()).isEqualTo(done.getBag());
        assertThat(replay.getEquipment()).isEqualTo(done.getEquipment());
        assertThat(f.messageIds(player)).as("重发什么都没变，不推面板").containsExactly(SWITCH);
        assertThat(switchTo(request.toBuilder().setSchemeId(1).build()).getErrorMessage().getId())
                .as("同一个请求号换了参数").isEqualTo(INVALID_PARAMETER);

        assertThat(switchTo(switching(1, 4).build()).getErrorMessage().getId()).isZero();
        assertThat(worn().values()).containsExactlyElementsOf(first);
    }

    @Test
    void 缺件的格子保持原样并列出来_没存过的方案等于全脱() {
        long sword = wear(1101), hat = wear(1201), newSword = give(3101), lostHat = give(3102);
        assertThat(save(saving(1, 1).addSlots(bind(3, newSword)).addSlots(bind(4, lostHat)).addSlots(bind(5, 0)))
                .getErrorMessage().getId()).isZero();
        inventory().takeInstance(lostHat);

        EquipLoadoutSchemeInfo shown = snapshot().getSchemes(0);
        assertThat(shown.getMissingCount()).isEqualTo(1);
        assertThat(shown.getSlots(1).getItemGuid()).isEqualTo(lostHat);
        assertThat(shown.getSlots(1).getStatus()).isEqualTo(EquipLoadoutSlotStatus.EQUIP_LOADOUT_SLOT_MISSING_OR_STORED);
        assertThat(shown.getSlots(1).hasItem()).isFalse();
        assertThat(shown.getSlots(2).getStatus()).isEqualTo(EquipLoadoutSlotStatus.EQUIP_LOADOUT_SLOT_EMPTY);

        SwitchEquipLoadoutResponse done = switchTo(switching(1, 2).build());
        assertThat(done.getErrorMessage().getId()).isZero();
        assertThat(done.getMissingSlotsList()).containsExactly(4);
        assertThat(worn()).isEqualTo(Map.of(3, newSword, 4, hat));
        assertThat(inventory().item(sword)).isNotNull();

        assertThat(switchTo(switching(2, 3).build()).getErrorMessage().getId()).isZero();
        assertThat(worn()).isEmpty();
    }

    @Test
    void 保存时逐项核对_不合格就什么都不写() {
        long sword = give(1101), ring = give(3201);
        for (Refusal refusal : List.of(
                new Refusal(saving(1, 1).setRequestId("too-short"), INVALID_PARAMETER),
                new Refusal(saving(3, 1), equip_error.kEquipLoadoutSchemeInvalid_VALUE),
                new Refusal(saving(1, 2), equip_error.kEquipLoadoutVersionChanged_VALUE),
                new Refusal(saving(1, 1).setRoleTag(5), INVALID_PARAMETER),
                new Refusal(saving(1, 1).setName("<b>"), equip_error.kEquipLoadoutNameInvalid_VALUE),
                new Refusal(saving(1, 1).setLinkedSkillSchemeId(3), INVALID_PARAMETER),
                new Refusal(saving(1, 1).setLinkedAttributeSchemeId(9), INVALID_PARAMETER),
                new Refusal(saving(1, 1).setLinkedPetId(77), INVALID_PARAMETER),
                new Refusal(saving(1, 1).setLinkedFormationId(6), INVALID_PARAMETER),
                new Refusal(saving(1, 1).addSlots(bind(1, sword)), SLOT_UNAVAILABLE),
                new Refusal(saving(1, 1).addSlots(bind(4, sword)), SLOT_UNAVAILABLE),
                new Refusal(saving(1, 1).addSlots(bind(3, sword)).addSlots(bind(3, sword)), INVALID_PARAMETER),
                new Refusal(saving(1, 1).addSlots(bind(7, ring)).addSlots(bind(8, ring)), equip_error.kEquipLoadoutDuplicateItem_VALUE),
                new Refusal(saving(1, 1).addSlots(bind(3, 404)), equip_error.kEquipItemNotFound_VALUE))) {
            SaveEquipLoadoutResponse reply = save(refusal.request());
            assertThat(reply.getErrorMessage().getId()).as("%s", refusal.request()).isEqualTo(refusal.tip());
            assertThat(reply.getSnapshot().getStateVersion()).as("失败也带最新快照").isEqualTo(1);
        }
        assertThat(player.equipLoadout()).isEqualTo(PlayerEquipLoadoutState.getDefaultInstance());
    }

    @Test
    void 切换时有一件穿不上或背包装不下_整套不动() {
        long sword = wear(1101), heavy = give(1102), plain = give(3101);
        assertThat(save(saving(1, 1).addSlots(bind(3, heavy))).getErrorMessage().getId()).as("等级不够也能先存着").isZero();
        assertThat(save(saving(2, 2).addSlots(bind(3, plain))).getErrorMessage().getId()).isZero();
        assertThat(switchTo(switching(1, 3).build()).getErrorMessage().getId()).isEqualTo(equip_error.kEquipLevelNotEnough_VALUE);

        assertThat(player.battleReservations().reserve(301L, f.clock.epochMillis() + 60_000L, Map.of(3101, 1L), inventory())).isTrue();
        assertThat(switchTo(switching(2, 3).build()).getErrorMessage().getId()).as("押在没结算的战斗里").isEqualTo(SLOT_UNAVAILABLE);
        player.battleReservations().release(301L);

        assertThat(save(saving(1, 3)).getErrorMessage().getId()).as("存成空方案").isZero();
        while (inventory().freeCells() > 0) give(1101);
        assertThat(switchTo(switching(1, 4).build()).getErrorMessage().getId()).as("全脱要一格").isEqualTo(SLOT_UNAVAILABLE);

        assertThat(worn()).isEqualTo(Map.of(3, sword));
        assertThat(player.equipLoadout().getActiveSchemeId()).isZero();
        assertThat(snapshot().getActiveSchemeId()).as("没切过按第一套报").isEqualTo(1);
    }

    @Test
    void 联动四样各切各的_切不了的只给一句提示() {
        assertThat(f.currency.add(player, Wallet.GOLD, 1_000, Reason.GM_GRANT).ok()).isTrue();
        int attributeScheme = f.attributes.createScheme(player, "").schemeId();
        long pet = f.pets.grant(player, PetService.STARTER_PET_TABLE_ID).petId();
        assertThat(save(saving(1, 1).setLinkedSkillSchemeId(2).setLinkedAttributeSchemeId(attributeScheme)
                .setLinkedPetId(pet).setLinkedFormationId(3)).getErrorMessage().getId()).isZero();
        assertThat(save(saving(2, 2).setLinkedSkillSchemeId(1).setLinkedAttributeSchemeId(1).setLinkedPetId(pet))
                .getErrorMessage().getId()).isZero();

        switchTo(switching(1, 3).build());
        assertThat(player.learnedSkills().activeLoadoutSchemeId()).as("没勾一键联动就只换装备").isZero();
        assertThat(player.season().equippedFormationId()).isZero();

        f.sink.clear();
        SwitchEquipLoadoutResponse linked = switchTo(switching(1, 4).setApplyLinkedSchemes(true).build());
        assertThat(linked.getErrorMessage().getId()).isZero();
        assertThat(linked.getLinkedNoticesList()).isEmpty();
        assertThat(player.learnedSkills().activeLoadoutSchemeId()).isEqualTo(2);
        assertThat(player.attributes().activeSchemeId()).isEqualTo(attributeScheme);
        assertThat(player.pets().activePetId()).isEqualTo(pet);
        assertThat(player.season().equippedFormationId()).isEqualTo(3);
        assertThat(f.messageIds(player)).containsExactly(PETS, PANEL, SWITCH);

        player.pets().setActivePetId(0);
        player.pets().takeTransferred(pet);
        SwitchEquipLoadoutResponse partial = switchTo(switching(2, 5).setApplyLinkedSchemes(true).build());
        assertThat(partial.getErrorMessage().getId()).isZero();
        assertThat(partial.getLinkedNoticesList()).containsExactly(
                ServerTextIds.encode(ServerTextIds.SERVER_LOADOUT_LINKED_ATTR_COOLDOWN),
                ServerTextIds.encode(ServerTextIds.SERVER_LOADOUT_LINKED_PET_NOT_FOUND));
        assertThat(player.learnedSkills().activeLoadoutSchemeId()).isEqualTo(1);
    }

    @Test
    void 席位到期只锁不删_激活的那套照样报() {
        long sword = wear(1101);
        player.setAfkPassExpiresAt(f.clock.epochMillis() / 1_000 + 60);
        assertThat(save(saving(4, 1).setCaptureCurrentEquipped(true)).getErrorMessage().getId()).isZero();
        assertThat(switchTo(switching(4, 2).build()).getErrorMessage().getId()).isZero();
        f.clock.advanceSeconds(61);

        EquipLoadoutSnapshot locked = snapshot();
        assertThat(locked.getUnlockedSchemeCount()).isEqualTo(2);
        assertThat(locked.getLightCardBonusSchemes()).isZero();
        assertThat(locked.getActiveSchemeId()).isEqualTo(4);
        assertThat(locked.getSchemes(3).getUnlocked()).isFalse();
        assertThat(locked.getSchemes(3).getSlots(0).getItemGuid()).isEqualTo(sword);
        assertThat(switchTo(switching(4, 3).build()).getErrorMessage().getId())
                .isEqualTo(equip_error.kEquipLoadoutSchemeInvalid_VALUE);
    }

    @Test
    void 方案随存档往返_没存过不写存档_单独解锁的入口恒拒绝() {
        assertThat(BattleFixture.persistentState(player).hasEquipLoadout()).isFalse();
        long sword = give(1101);
        assertThat(save(saving(2, 1).setName("辅助").setRoleTag(3).addSlots(bind(3, sword)).setLinkedFormationId(5))
                .getErrorMessage().getId()).isZero();
        ScenePlayer back = new BattleFixture().enter(12, player.playerId(), BattleFixture.persistentState(player));
        assertThat(back.equipLoadout()).isEqualTo(player.equipLoadout());

        UnlockEquipLoadoutResponse refused = call("UnlockEquipLoadout", UnlockEquipLoadoutRequest.newBuilder()
                .setClientRequestId(9).setExpectedUnlockedCount(2).build(), UnlockEquipLoadoutResponse.parser());
        assertThat(refused.getErrorMessage().getId()).isEqualTo(common_error.kFeatureUnavailable_VALUE);
        assertThat(refused.getOutcome()).isEqualTo(UnlockEquipLoadoutResponse.Outcome.REJECTED);
        assertThat(refused.getClientRequestId()).isEqualTo(9);
        assertThat(refused.getCurrentUnlockedCount()).isEqualTo(2);
        assertThat(refused.getSnapshot()).isEqualTo(snapshot());
    }

    @Test
    void 两格对调只换位_缺件那格的原件被方案挪走时不再留下() {
        long left = wear(3201), right = wear(3201);
        assertThat(save(saving(1, 1).addSlots(bind(7, right)).addSlots(bind(8, left))).getErrorMessage().getId()).isZero();
        assertThat(switchTo(switching(1, 2).build()).getErrorMessage().getId()).isZero();
        assertThat(worn()).isEqualTo(Map.of(7, right, 8, left));

        EquipLoadoutRules.SwapPlan partial = EquipLoadoutRules.plan(Map.of(7, 1L, 8, 2L), Map.of(7, 99L, 8, 1L), guid -> false);
        assertThat(partial.missing()).containsExactly(7);
        assertThat(partial.incoming()).isEmpty();
        assertThat(partial.shifted()).isEqualTo(Map.of(8, 1L));
        assertThat(partial.outgoing()).isEqualTo(Map.of(8, 2L));
        assertThat(partial.extraBagCells()).isEqualTo(1);
    }

    private SaveEquipLoadoutRequest.Builder saving(int schemeId, long version) {
        return SaveEquipLoadoutRequest.newBuilder().setSchemeId(schemeId).setStateVersion(version).setRequestId(nextRequestId());
    }

    private SwitchEquipLoadoutRequest.Builder switching(int schemeId, long version) {
        return SwitchEquipLoadoutRequest.newBuilder().setSchemeId(schemeId).setStateVersion(version).setRequestId(nextRequestId());
    }

    private String nextRequestId() {
        return "loadout-request-" + ++requests;
    }

    private static EquipLoadoutSlotBinding bind(int slot, long guid) {
        return EquipLoadoutSlotBinding.newBuilder().setSlot(slot).setItemGuid(guid).build();
    }

    private SaveEquipLoadoutResponse save(SaveEquipLoadoutRequest.Builder request) {
        return call("SaveEquipLoadout", request.build(), SaveEquipLoadoutResponse.parser());
    }

    private SwitchEquipLoadoutResponse switchTo(SwitchEquipLoadoutRequest request) {
        return call("SwitchEquipLoadout", request, SwitchEquipLoadoutResponse.parser());
    }

    private EquipLoadoutSnapshot snapshot() {
        return call("GetEquipLoadouts", GetEquipLoadoutsRequest.getDefaultInstance(), GetEquipLoadoutsResponse.parser()).getSnapshot();
    }

    private long give(int configId) {
        Bag.AddResult added = f.bags.addItems(player, BagType.INVENTORY, Map.of(configId, 1L), Reason.GM_GRANT, 0, "");
        assertThat(added.tip()).isZero();
        return added.written().getFirst().guids().getFirst();
    }

    private long wear(int configId) {
        long guid = give(configId);
        assertThat(f.equipment.equip(player, guid).tip()).isZero();
        return guid;
    }

    private Map<Integer, Long> worn() {
        Map<Integer, Long> slots = new TreeMap<>();
        for (BagItem item : player.bags().bag(BagType.EQUIPMENT).items()) slots.put(item.slot(), item.guid());
        return slots;
    }

    private Bag inventory() {
        return player.bags().bag(BagType.INVENTORY);
    }

    private <T extends Message> T call(String method, Message request, Parser<T> parser) {
        int messageId = Contracts.REGISTRY.requireId(BAG, method);
        long requestId = f.request(player, messageId, request);
        try {
            return parser.parseFrom(f.pushes(player, messageId).stream().filter(m -> m.getId() == requestId)
                    .findFirst().orElseThrow().getSerializedMessage());
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException(e);
        }
    }
}
