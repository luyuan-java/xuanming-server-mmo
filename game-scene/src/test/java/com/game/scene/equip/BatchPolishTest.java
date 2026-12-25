package com.game.scene.equip;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.player.store.state.EquipmentFixedAffixState;
import com.game.player.store.state.EquipmentState;
import com.game.proto.CommitEquipmentCraftRequest;
import com.game.proto.CommitEquipmentCraftResponse;
import com.game.proto.EquipmentCraftChoice;
import com.game.proto.EquipmentCraftPreview;
import com.game.proto.GetEquipmentCraftRulesRequest;
import com.game.proto.GetEquipmentCraftRulesResponse;
import com.game.proto.PolishStepTrace;
import com.game.proto.PreviewEquipmentCraftRequest;
import com.game.proto.PreviewEquipmentCraftResponse;
import com.game.scene.audit.AssetAudit.Reason;
import com.game.scene.battle.BattleFixture;
import com.game.scene.player.Bag;
import com.game.scene.player.BagItem;
import com.game.scene.player.BagType;
import com.game.scene.player.Wallet;
import com.game.scene.testing.Contracts;
import com.game.scene.world.ScenePlayer;
import com.game.table.CommonErrorTip.common_error;
import com.game.table.EquipErrorTip.equip_error;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 连磨（406 的 target_quality_tier / max_polish_attempts）与打磨手续费扣哪种银两；对照 mmorpg {@code player_equipment_v1.cpp}。 */
class BatchPolishTest {

    private static final int SAND = EquipCraftQualityRules.POLISH_SAND_CONFIG_ID;
    private static final int WEAPON = 3101;
    private static final int AFFIX = 101;

    private final BattleFixture f = new BattleFixture();
    private final ScenePlayer player = f.enter(11, 6301);
    private final ByteString rules = call("GetEquipmentCraftRules", GetEquipmentCraftRulesRequest.getDefaultInstance(),
            GetEquipmentCraftRulesResponse.parser()).getRulesFingerprint();
    private long clientRequestIds = 100;

    @Test
    void 连磨达标即停_砂银两与熟练度都按实际手数算_重发照回执作答() {
        long weapon = weapon(false, 1, 0);
        give(SAND, 6, false);
        fund(Wallet.GOLD, 1_000);
        rolls(7500, 8800, 9999);
        EquipmentCraftChoice.Builder batch = polish(weapon).setTargetQualityTier(4).setMaxPolishAttempts(8);

        EquipmentCraftPreview quoted = preview(batch).getPreview();
        assertThat(quoted.getAvailable()).isTrue();
        assertThat(quoted.getMaxPolishAttempts()).as("砂只够 6 手").isEqualTo(6);
        assertThat(quoted.getMaxPolishSandCost()).isEqualTo(6);
        assertThat(quoted.getMaxPolishGoldCost()).isEqualTo(120);
        assertThat(quoted.getGoldCost()).as("仍是单手价").isEqualTo(20);

        CommitEquipmentCraftRequest order = order(batch);
        CommitEquipmentCraftResponse done = commit(order);
        assertThat(done.getOutcome()).isEqualTo(CommitEquipmentCraftResponse.Outcome.APPLIED);
        assertThat(done.getResultQualityTier()).isEqualTo(4);
        assertThat(done.getResultPolishPityCount()).isEqualTo(2);
        assertThat(done.getGuaranteedByPity()).isFalse();
        assertThat(done.getPolishAttemptsUsed()).isEqualTo(2);
        assertThat(done.getActualGoldSpent()).isEqualTo(40);
        assertThat(done.getPolishStepsList()).containsExactly(step(1, 3, 1, 3), step(2, 4, 3, 4));
        assertThat(done.getForgeMastery().getExp()).isEqualTo(2);
        assertThat(inventory().total(SAND)).isEqualTo(4);
        assertThat(balance(Wallet.GOLD)).isEqualTo(960);

        CommitEquipmentCraftResponse replay = commit(order);
        assertThat(replay.getReplayed()).isTrue();
        assertThat(replay.getPolishAttemptsUsed()).isEqualTo(2);
        assertThat(replay.getActualGoldSpent()).isEqualTo(40);
        assertThat(replay.getPolishStepsList()).as("逐手明细不进回执").isEmpty();
        assertThat(inventory().total(SAND)).isEqualTo(4);
        assertThat(balance(Wallet.GOLD)).isEqualTo(960);
    }

    @Test
    void 没确认混用绑定料就只磨到可交易砂用完_累计第八手保底出极品就停() {
        long weapon = weapon(false, 4, 2);
        give(SAND, 4, false);
        give(SAND, 5, true);
        fund(Wallet.GOLD, 1_000);
        rolls();
        EquipmentCraftChoice.Builder toMax = polish(weapon).setTargetQualityTier(5);

        CommitEquipmentCraftResponse first = commit(order(toMax));
        assertThat(first.getPolishAttemptsUsed()).isEqualTo(4);
        assertThat(first.getResultQualityTier()).isEqualTo(4);
        assertThat(first.getResultPolishPityCount()).isEqualTo(6);
        assertThat(inventory().totalTradable(SAND)).isZero();
        assertThat(inventory().total(SAND)).as("绑定砂一份没动").isEqualTo(5);

        give(SAND, 3, false);
        CommitEquipmentCraftResponse second = commit(order(toMax));
        assertThat(second.getPolishAttemptsUsed()).isEqualTo(2);
        assertThat(second.getResultQualityTier()).isEqualTo(5);
        assertThat(second.getResultPolishPityCount()).isZero();
        assertThat(second.getGuaranteedByPity()).isTrue();
        assertThat(second.getPolishStepsList()).extracting(PolishStepTrace::getGuaranteedByPity).containsExactly(false, true);
        assertThat(inventory().totalTradable(SAND)).isEqualTo(1);
        assertThat(inventory().item(weapon).bound()).isFalse();
    }

    @Test
    void 银两只够几手就最多磨几手_一手都不够才回银两不足() {
        long weapon = weapon(false, 1, 0);
        give(SAND, 8, false);
        fund(Wallet.GOLD, 59);
        rolls();
        EquipmentCraftChoice.Builder batch = polish(weapon).setMaxPolishAttempts(8);

        assertThat(preview(batch).getPreview().getMaxPolishAttempts()).isEqualTo(2);
        assertThat(commit(order(batch)).getPolishAttemptsUsed()).isEqualTo(2);
        assertThat(balance(Wallet.GOLD)).isEqualTo(19);

        EquipmentCraftPreview broke = preview(batch).getPreview();
        assertThat(broke.getAvailable()).isFalse();
        assertThat(broke.getUnavailableTip()).isEqualTo(equip_error.kEquipCraftGoldNotEnough_VALUE);
        assertThat(broke.getMaxPolishAttempts()).as("最少按一手报价").isEqualTo(1);
        CommitEquipmentCraftResponse rejected = commit(order(batch));
        assertThat(rejected.getOutcome()).isEqualTo(CommitEquipmentCraftResponse.Outcome.REJECTED);
        assertThat(rejected.getErrorMessage().getId()).isEqualTo(equip_error.kEquipCraftGoldNotEnough_VALUE);
        assertThat(inventory().total(SAND)).isEqualTo(6);
        assertThat(balance(Wallet.GOLD)).isEqualTo(19);
    }

    @Test
    void 连磨参数越界_与定星符同用_别的操作带连磨字段都是非法参数() {
        long weapon = weapon(false, 3, 0);
        give(SAND, 8, false);
        fund(Wallet.GOLD, 1_000);
        rolls();
        for (EquipmentCraftChoice.Builder bad : List.of(
                polish(weapon).setMaxPolishAttempts(9),
                polish(weapon).setMaxPolishAttempts(-1),
                polish(weapon).setTargetQualityTier(3),
                polish(weapon).setTargetQualityTier(6),
                polish(weapon).setTargetQualityTier(5).setUseGuaranteeCharm(true),
                polish(weapon).setMaxPolishAttempts(2).setUseGuaranteeCharm(true),
                polish(weapon).setOperation(EquipmentCraftChoice.Operation.REFORGE_AFFIX).setAffixId(102).setMaxPolishAttempts(1),
                polish(weapon).setOperation(EquipmentCraftChoice.Operation.REFORGE_AFFIX).setAffixId(102).setTargetQualityTier(4))) {
            assertThat(preview(bad).getErrorMessage().getId()).as("%s", bad).isEqualTo(common_error.kInvalidParameter_VALUE);
            assertThat(commit(order(bad)).getErrorMessage().getId()).as("%s", bad).isEqualTo(common_error.kInvalidParameter_VALUE);
        }
        assertThat(inventory().total(SAND)).isEqualTo(8);

        CommitEquipmentCraftResponse single = commit(order(polish(weapon).setMaxPolishAttempts(1)));
        assertThat(single.getPolishAttemptsUsed()).as("上限填 1 就是单次打磨").isEqualTo(1);
        assertThat(single.getActualGoldSpent()).isEqualTo(20);
    }

    @Test
    void 绑定装备的手续费先扣绑银_可交易装备哪怕这次会转绑也只扣流通银两() {
        long bound = weapon(true, 1, 0);
        give(SAND, 4, true);
        fund(Wallet.BOUND_GOLD, 50);
        fund(Wallet.GOLD, 100);
        rolls();
        CommitEquipmentCraftResponse batch = commit(order(polish(bound).setMaxPolishAttempts(3)));
        assertThat(batch.getPolishAttemptsUsed()).isEqualTo(3);
        assertThat(batch.getActualGoldSpent()).isEqualTo(60);
        assertThat(balance(Wallet.BOUND_GOLD)).isZero();
        assertThat(balance(Wallet.GOLD)).isEqualTo(90);

        long tradable = weapon(false, 1, 0);
        fund(Wallet.BOUND_GOLD, 1_000);
        assertThat(commit(order(polish(tradable).setAllowBoundMaterials(true))).getErrorMessage().getId()).isZero();
        assertThat(inventory().item(tradable).bound()).as("用了绑定砂，成品转绑").isTrue();
        assertThat(balance(Wallet.BOUND_GOLD)).isEqualTo(1_000);
        assertThat(balance(Wallet.GOLD)).isEqualTo(70);
    }

    @Test
    void 背包满时打造回背包空间不足() {
        give(EquipmentCraftService.CRAFTING_MATERIAL_ID, 90, false);
        while (inventory().freeCells() > 0) {
            weapon(false, 1, 0);
        }
        EquipmentCraftChoice.Builder create = EquipmentCraftChoice.newBuilder()
                .setOperation(EquipmentCraftChoice.Operation.CREATE_ITEM).setConfigId(WEAPON);
        assertThat(preview(create).getPreview().getUnavailableTip()).isEqualTo(Bag.NO_SPACE);
        assertThat(commit(order(create)).getErrorMessage().getId()).isEqualTo(Bag.NO_SPACE);
        assertThat(inventory().total(EquipmentCraftService.CRAFTING_MATERIAL_ID)).isEqualTo(90);
    }

    private static PolishStepTrace step(int index, int rolled, int before, int after) {
        return PolishStepTrace.newBuilder().setAttemptIndex(index).setRolledTier(rolled).setTierBefore(before)
                .setTierAfter(after).build();
    }

    private long weapon(boolean bound, int tier, int pity) {
        Bag.AddResult added = f.bags.addItems(player, BagType.INVENTORY, Map.of(WEAPON, 1L), bound, Reason.GM_GRANT, 0, "");
        assertThat(added.tip()).isZero();
        BagItem item = inventory().item(added.written().getFirst().guids().getFirst());
        item.equipment(EquipmentState.newBuilder().addFixedAffixes(EquipmentFixedAffixState.newBuilder()
                .setSlot(1).setAffixId(AFFIX).setQualityTier(tier).setPolishPityCount(pity)).build());
        return item.guid();
    }

    private void give(int configId, long count, boolean bound) {
        assertThat(f.bags.addItems(player, BagType.INVENTORY, Map.of(configId, count), bound, Reason.GM_GRANT, 0, "").tip()).isZero();
    }

    private void fund(int currencyType, long amount) {
        assertThat(f.currency.add(player, currencyType, amount, Reason.GM_GRANT).ok()).isTrue();
    }

    /** 依次掷出这些点数，用完之后一直掷 0（凡品）。 */
    private void rolls(int... values) {
        Iterator<Integer> next = Arrays.stream(values).iterator();
        f.craft.setQualityRollForTest(bound -> next.hasNext() ? next.next() : 0);
    }

    private static EquipmentCraftChoice.Builder polish(long itemId) {
        return EquipmentCraftChoice.newBuilder().setOperation(EquipmentCraftChoice.Operation.POLISH_AFFIX)
                .setItemId(itemId).setAffixSlot(1);
    }

    private CommitEquipmentCraftRequest order(EquipmentCraftChoice.Builder choice) {
        return CommitEquipmentCraftRequest.newBuilder().setClientRequestId(++clientRequestIds).setRulesFingerprint(rules)
                .setExpectedForgeRevision(player.clientRequestLedger().forgeRevision()).setChoice(choice).build();
    }

    private CommitEquipmentCraftResponse commit(CommitEquipmentCraftRequest order) {
        return call("CommitEquipmentCraft", order, CommitEquipmentCraftResponse.parser());
    }

    private PreviewEquipmentCraftResponse preview(EquipmentCraftChoice.Builder choice) {
        return call("PreviewEquipmentCraft", PreviewEquipmentCraftRequest.newBuilder().setChoice(choice).build(),
                PreviewEquipmentCraftResponse.parser());
    }

    private Bag inventory() {
        return player.bags().bag(BagType.INVENTORY);
    }

    private long balance(int currencyType) {
        return player.wallet().balance(currencyType);
    }

    private <T extends Message> T call(String method, Message request, Parser<T> parser) {
        int messageId = Contracts.REGISTRY.requireId("SceneBagClientPlayer", method);
        long requestId = f.request(player, messageId, request);
        try {
            return parser.parseFrom(f.pushes(player, messageId).stream().filter(m -> m.getId() == requestId)
                    .findFirst().orElseThrow().getSerializedMessage());
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException(e);
        }
    }
}
