package com.game.scene.equip;

import com.game.contract.MessageIdRegistry;
import com.game.proto.AttributePanelChangedS2C;
import com.game.proto.GetEquipLoadoutsRequest;
import com.game.proto.PetListChangedS2C;
import com.game.proto.SaveEquipLoadoutRequest;
import com.game.proto.SwitchEquipLoadoutRequest;
import com.game.proto.UnlockEquipLoadoutRequest;
import com.game.scene.attribute.AttributeService;
import com.game.scene.pet.PetService;
import com.game.scene.world.BattlePolicy;
import com.game.scene.world.FreezePolicy;
import com.game.scene.world.SceneFeature;

/** 装备流派方案的客户端入口：536 查询、537 保存、538 切换、539 单独解锁（已退役，恒拒绝）。 */
public final class EquipLoadoutFeature implements SceneFeature {

    private static final String SERVICE = "SceneBagClientPlayer";

    private final EquipLoadoutService loadouts;
    private final AttributeService attributes;
    private final PetService pets;
    private final int notifyPanel;
    private final int notifyPets;

    public EquipLoadoutFeature(EquipLoadoutService loadouts, AttributeService attributes, PetService pets, MessageIdRegistry registry) {
        this.loadouts = loadouts;
        this.attributes = attributes;
        this.pets = pets;
        this.notifyPanel = registry.requireId("SceneAttributeClientPlayer", "NotifyAttributePanelChanged");
        this.notifyPets = registry.requireId("ScenePetClientPlayer", "NotifyPetListChanged");
    }

    @Override
    public void register(Registrar r) {
        r.on(SERVICE, "GetEquipLoadouts", GetEquipLoadoutsRequest.class, FreezePolicy.READ_ONLY, BattlePolicy.ALLOW,
                (call, request) -> call.reply(loadouts.get(call.player())));
        r.on(SERVICE, "SaveEquipLoadout", SaveEquipLoadoutRequest.class, FreezePolicy.GATED, BattlePolicy.GATED,
                (call, request) -> {
                    var outcome = loadouts.save(call.player(), request);
                    if (outcome.changed()) {
                        call.world().requestKeyProgressSave(call.player());
                    }
                    call.reply(outcome.response());
                });
        r.on(SERVICE, "SwitchEquipLoadout", SwitchEquipLoadoutRequest.class, FreezePolicy.GATED, BattlePolicy.GATED,
                (call, request) -> {
                    var outcome = loadouts.switchTo(call.player(), request);
                    if (outcome.petsChanged()) {
                        call.push(notifyPets, PetListChangedS2C.newBuilder().setPets(pets.buildList(call.player())).build());
                    }
                    if (outcome.changed()) {
                        call.push(notifyPanel, AttributePanelChangedS2C.newBuilder()
                                .setPanel(attributes.buildPanel(call.player())).build());
                        call.world().requestKeyProgressSave(call.player());
                    }
                    call.reply(outcome.response());
                });
        r.on(SERVICE, "UnlockEquipLoadout", UnlockEquipLoadoutRequest.class, FreezePolicy.GATED, BattlePolicy.GATED,
                (call, request) -> call.reply(loadouts.unlock(call.player(), request)));
    }
}
