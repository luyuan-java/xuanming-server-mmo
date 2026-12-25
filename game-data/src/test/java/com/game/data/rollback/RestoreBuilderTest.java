package com.game.data.rollback;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.data.rollback.RestoreBuilder.CurrencyChange;
import com.game.data.rollback.RestoreBuilder.ItemChange;
import com.game.data.rollback.RestoreBuilder.Restored;
import com.game.data.store.PersistedPlayer;
import com.game.data.store.PlayerSnapshotEntry;
import com.game.player.store.state.BattleLedgerEntry;
import com.game.player.store.state.BattleLedgerState;
import com.game.player.store.state.BagItemState;
import com.game.player.store.state.BagState;
import com.game.player.store.state.CurrencyState;
import com.game.player.store.state.EquipmentGemState;
import com.game.player.store.state.EquipmentState;
import com.game.player.store.state.InboxDomainCursorState;
import com.game.player.store.state.InboxLedgerState;
import com.game.player.store.state.ItemGainBlockState;
import com.game.player.store.state.PlayerState;
import com.game.player.store.state.PlayerSkillBookState;
import com.game.player.store.state.PlayerSkillEntry;
import com.game.player.store.state.Vitals;
import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** 恢复内容（T-R2，data-ops-spec §4.5）：FULL 整份替换、封禁保留、SECTIONS 以现档为底、未知字段、资产变化。 */
class RestoreBuilderTest {

    @Test
    void 技能修习随银两一起回档_不会返还费用却保留新重数() {
        var unknown = UnknownFieldSet.newBuilder()
                .addField(901, UnknownFieldSet.Field.newBuilder().addVarint(77).build()).build();
        var oldBook = PlayerSkillBookState.newBuilder().setUnknownFields(unknown)
                .addEntries(PlayerSkillEntry.newBuilder().setSkillId(101).setRank(1).setUnknownFields(unknown)).build();
        var newBook = oldBook.toBuilder().setEntries(0, oldBook.getEntries(0).toBuilder().setRank(2)).build();
        var before = PlayerState.newBuilder().setSkills(oldBook)
                .setCurrency(CurrencyState.newBuilder().addBalances(1000)).build();
        var after = before.toBuilder().setSkills(newBook)
                .setCurrency(CurrencyState.newBuilder().addBalances(500).addBlockedTypes(0)).build();

        assertThat(RollbackSection.ASSET_FIELDS).contains(PlayerState.SKILLS_FIELD_NUMBER);
        for (Set<RollbackSection> sections : List.of(Set.<RollbackSection>of(), Set.of(RollbackSection.ASSETS))) {
            var restored = RestoreBuilder.build(snapshot(before), current(after.toByteArray()), sections);
            assertThat(restored.state().getSkills()).isEqualTo(oldBook);
            assertThat(restored.state().getCurrency().getBalancesList()).containsExactly(1000L);
            assertThat(restored.state().getCurrency().getBlockedTypesList()).containsExactly(0);
            assertThat(restored.currency()).containsExactly(new CurrencyChange(0, 500, 1000));
        }
    }

    @Test
    void 技能字段上线前快照回档_清除修习与费用保持同一时点() {
        var before = PlayerState.newBuilder().setCurrency(CurrencyState.newBuilder().addBalances(1000)).build();
        var after = before.toBuilder().setCurrency(CurrencyState.newBuilder().addBalances(500))
                .setSkills(PlayerSkillBookState.newBuilder()
                        .addEntries(PlayerSkillEntry.newBuilder().setSkillId(101).setRank(2))).build();
        for (Set<RollbackSection> sections : List.of(Set.<RollbackSection>of(), Set.of(RollbackSection.ASSETS))) {
            var restored = RestoreBuilder.build(snapshot(before), current(after.toByteArray()), sections);
            assertThat(restored.state().hasSkills()).isFalse();
            assertThat(restored.state().getCurrency().getBalancesList()).containsExactly(1000L);
        }
    }

    @Test
    void 仅回档等级时保留技能存储重数及已扣银两_生效上限由场景重算() {
        var before = PlayerState.newBuilder().setCurrency(CurrencyState.newBuilder().addBalances(1000)).build();
        var after = before.toBuilder().setCurrency(CurrencyState.newBuilder().addBalances(500))
                .setSkills(PlayerSkillBookState.newBuilder()
                        .addEntries(PlayerSkillEntry.newBuilder().setSkillId(101).setRank(2))).build();
        var restored = RestoreBuilder.build(snapshot(before), current(after.toByteArray()), Set.of(RollbackSection.LEVEL));
        assertThat(restored.state().getSkills()).isEqualTo(after.getSkills());
        assertThat(restored.state().getCurrency()).isEqualTo(after.getCurrency());
        assertThat(restored.currency()).isEmpty();
        assertThat(restored.level()).isEqualTo(5);
    }

    @Test
    @SuppressWarnings("unchecked")
    void 资产回档预演显示同实例强化镶嵌和未知字段_不虚构数量流水() {
        var original = BagItemState.newBuilder().setItemUuid(11).setConfigId(501).setStackSize(1)
                .setEquipment(EquipmentState.newBuilder().setEnhanceLevel(1)).build();
        var now = original.toBuilder().setBagType(1).setPos(2);
        now.getEquipmentBuilder().setEnhanceLevel(2).addGems(EquipmentGemState.newBuilder().setGemConfigId(7))
                .setUnknownFields(UnknownFieldSet.newBuilder()
                        .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1).build()).build());
        var snap = PlayerState.newBuilder().setBag(BagState.newBuilder().addItems(original)).build();
        var cur = PlayerState.newBuilder().setBag(BagState.newBuilder().addItems(now)).build();
        for (Set<RollbackSection> sections : List.of(Set.<RollbackSection>of(), Set.of(RollbackSection.ASSETS))) {
            Restored result = RestoreBuilder.build(snapshot(snap), current(cur.toByteArray()), sections);
            assertThat(result.state().getBag()).isEqualTo(snap.getBag());
            assertThat(result.items()).isEmpty();
            var view = (Map<String, Object>) result.detail().get("items");
            assertThat(view).containsEntry("added", 0).containsEntry("removed", 0).containsEntry("stackChanged", 0)
                    .containsEntry("instanceChangedCount", 1).containsEntry("instanceChangesTruncated", false);
            var instances = (List<Map<String, Object>>) view.get("instanceChanged");
            var changes = (List<Map<String, Object>>) instances.getFirst().get("changes");
            assertThat(changes).extracting(change -> change.get("path")).containsExactlyInAnyOrder(
                    "bag.items{11}.bag_type", "bag.items{11}.pos", "bag.items{11}.equipment.enhance_level",
                    "bag.items{11}.equipment.gems[0]", "bag.items{11}.equipment.<unknown>");
        }
    }

    private static PlayerSnapshotEntry snapshot(PlayerState state) {
        PlayerSnapshotEntry e = new PlayerSnapshotEntry();
        e.setSnapshotId(5);
        e.setPlayerId(1);
        e.setTimeMs(1000);
        e.setLevel(5);
        e.setSceneConfigId(2002);
        e.setPosX(1);
        e.setPosY(2);
        e.setPosZ(3);
        e.setPlayerState(state.toByteArray());
        return e;
    }

    private static PersistedPlayer current(byte[] state) {
        PersistedPlayer p = new PersistedPlayer();
        p.setPlayerId(1);
        p.setLevel(9);
        p.setSceneConfigId(1001);
        p.setPosX(7);
        p.setStateData(state);
        p.setStateUpdatedAt(2000L);
        p.setStateSavedEpoch(0L);
        return p;
    }

    @Test
    void 缺失存档或元数据不能构造回档素材_合法空protobuf可读取() {
        PersistedPlayer p = new PersistedPlayer();
        assertThatThrownBy(p::stateBytes).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(p::savedEpoch).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(p::persistedAtMs).isInstanceOf(IllegalStateException.class);
        p.setStateData(new byte[0]);p.setStateSavedEpoch(0L);p.setStateUpdatedAt(2000L);
        assertThat(p.stateBytes()).isEmpty();assertThat(p.savedEpoch()).isZero();assertThat(p.persistedAtMs()).isEqualTo(2000L);
        p.setStateSavedEpoch(null);
        assertThatThrownBy(p::stateBytes).isInstanceOf(IllegalStateException.class);
        p.setStateSavedEpoch(0L);p.setStateData(null);
        assertThatThrownBy(p::stateBytes).isInstanceOf(IllegalStateException.class);
    }

    /** 带一个本版本不认识的字段（字段号 99）的玩家状态。 */
    private static PlayerState withUnknown(PlayerState state, String marker) {
        return state.toBuilder().setUnknownFields(UnknownFieldSet.newBuilder()
                .addField(99, UnknownFieldSet.Field.newBuilder().addLengthDelimited(ByteString.copyFromUtf8(marker)).build())
                .build()).build();
    }

    @Test
    void FULL_整份换成快照含未知字段_快照之后新增的段清掉_封禁保留现档() {
        PlayerState snap = withUnknown(RollbackJobSqlTest.snapshotState(), "snap");
        PlayerState cur = withUnknown(RollbackJobSqlTest.currentState().toBuilder()
                .setVitals(Vitals.newBuilder().setHealth(3)).build(), "cur");

        Restored r = RestoreBuilder.build(snapshot(snap), current(cur.toByteArray()), EnumSet.noneOf(RollbackSection.class));

        assertThat(r.state().getUnknownFields().getField(99).getLengthDelimitedList())
                .containsExactly(ByteString.copyFromUtf8("snap"));
        assertThat(r.state().hasVitals()).isFalse();
        assertThat(r.state().getCurrency().getBalancesList()).containsExactly(1000L, 0L);
        assertThat(r.state().getCurrency().getBlockedTypesList()).containsExactly(0);
        assertThat(r.level()).isEqualTo(5);
        assertThat(r.sceneConfigId()).isEqualTo(2002);
        assertThat(r.posX()).isEqualTo(1);
        assertThat(r.currency()).containsExactly(new CurrencyChange(0, 1500, 1000), new CurrencyChange(1, 20, 0));
        assertThat(r.items()).containsExactly(new ItemChange(1, 100, 7, 5), new ItemChange(2, 200, 1, 0));
        assertThat(r.assetsRestored()).isTrue();
    }

    @Test
    void FULL_快照与现档都没有货币段也没有封禁_不凭空造货币段() {
        PlayerState empty = PlayerState.getDefaultInstance();
        Restored r = RestoreBuilder.build(snapshot(empty), current(empty.toByteArray()), Set.of());
        assertThat(r.state()).isEqualTo(empty);
        assertThat(r.currency()).isEmpty();
    }

    @Test
    void FULL_现档损坏_允许_封禁取快照值_不写流水() {
        PlayerState snap = RollbackJobSqlTest.snapshotState().toBuilder()
                .setCurrency(CurrencyState.newBuilder().addBalances(5).addBlockedTypes(2)).build();
        Restored r = RestoreBuilder.build(snapshot(snap), current(new byte[] {(byte) 0xFF, 0x01}), Set.of());
        assertThat(r.currentValid()).isFalse();
        assertThat(r.state()).isEqualTo(snap);
        assertThat(r.currency()).isEmpty();
        assertThat(r.detail()).containsKey("currentStateInvalid");
    }

    @Test
    void SECTIONS_现档损坏_state_invalid_快照损坏一律state_invalid() {
        assertThatThrownBy(() -> RestoreBuilder.build(snapshot(RollbackJobSqlTest.snapshotState()),
                current(new byte[] {(byte) 0xFF, 0x01}), EnumSet.of(RollbackSection.LEVEL)))
                .isInstanceOfSatisfying(RestoreBuilder.StateInvalidException.class,
                        e -> assertThat(e.side()).isEqualTo("current"));
        PlayerSnapshotEntry broken = snapshot(PlayerState.getDefaultInstance());
        broken.setPlayerState(new byte[] {(byte) 0xFF, 0x01});
        assertThatThrownBy(() -> RestoreBuilder.build(broken, current(new byte[0]), Set.of()))
                .isInstanceOfSatisfying(RestoreBuilder.StateInvalidException.class,
                        e -> assertThat(e.side()).isEqualTo("snapshot"));
    }

    @Test
    void SECTIONS_以现档为底_只换选中段_两边相同的未知字段照留_资产组四段一起_封禁保留() {
        PlayerState snap = withUnknown(RollbackJobSqlTest.snapshotState(), "same");
        PlayerState cur = withUnknown(RollbackJobSqlTest.currentState(), "same");

        Restored r = RestoreBuilder.build(snapshot(snap), current(cur.toByteArray()),
                EnumSet.of(RollbackSection.ASSETS, RollbackSection.MISSION, RollbackSection.FACING));

        assertThat(r.state().getUnknownFields().getField(99).getLengthDelimitedList())
                .containsExactly(ByteString.copyFromUtf8("same"));
        assertThat(r.state().getCurrency().getBalancesList()).containsExactly(1000L, 0L);
        assertThat(r.state().getCurrency().getBlockedTypesList()).containsExactly(0);
        assertThat(r.state().getBag()).isEqualTo(snap.getBag());
        assertThat(r.state().getPets()).isEqualTo(snap.getPets());
        assertThat(r.state().getMission()).isEqualTo(snap.getMission());
        assertThat(r.state().getFacing()).isEqualTo(snap.getFacing());
        // level / position 没选：行列取现档
        assertThat(r.level()).isEqualTo(9);
        assertThat(r.sceneConfigId()).isEqualTo(1001);
        assertThat(r.posX()).isEqualTo(7);
    }

    @Test
    void SECTIONS_选了assets而两边的未知顶层字段不同_拒绝_unknown_sections_列出字段号() {
        // 较新的 scene 写下了本版本不认识的段（可能是新账本）：资产回到快照而它留在现档 → 账本与资产对不上，fail-closed
        PlayerState snap = withUnknown(RollbackJobSqlTest.snapshotState(), "snap");
        PlayerState cur = withUnknown(RollbackJobSqlTest.currentState(), "cur");
        assertThatThrownBy(() -> RestoreBuilder.build(snapshot(snap), current(cur.toByteArray()),
                EnumSet.of(RollbackSection.ASSETS)))
                .isInstanceOfSatisfying(RestoreBuilder.UnknownSectionsException.class,
                        e -> assertThat(e.fields()).containsExactly(99))
                .isInstanceOf(RestoreBuilder.StateInvalidException.class);
        // 只有一边有也算不同
        assertThatThrownBy(() -> RestoreBuilder.build(snapshot(RollbackJobSqlTest.snapshotState()),
                current(cur.toByteArray()), EnumSet.of(RollbackSection.ASSETS, RollbackSection.LEVEL)))
                .isInstanceOf(RestoreBuilder.UnknownSectionsException.class);
    }

    @Test
    void SECTIONS_不动资产组时_现档的未知字段保留_不拒绝() {
        PlayerState snap = withUnknown(RollbackJobSqlTest.snapshotState(), "snap");
        PlayerState cur = withUnknown(RollbackJobSqlTest.currentState(), "cur");

        Restored r = RestoreBuilder.build(snapshot(snap), current(cur.toByteArray()),
                EnumSet.of(RollbackSection.FACING, RollbackSection.LEVEL));

        assertThat(r.state().getUnknownFields().getField(99).getLengthDelimitedList())
                .containsExactly(ByteString.copyFromUtf8("cur"));
        assertThat(r.state().getFacing()).isEqualTo(snap.getFacing());
        assertThat(r.state().getCurrency()).isEqualTo(cur.getCurrency());
        assertThat(r.level()).isEqualTo(5);
    }

    @Test
    void SECTIONS_快照没有的段_清掉_不动资产时不出资产变化() {
        PlayerState snap = PlayerState.newBuilder().setCurrency(CurrencyState.newBuilder().addBalances(1)).build();
        PlayerState cur = RollbackJobSqlTest.currentState().toBuilder().setVitals(Vitals.newBuilder().setHealth(3)).build();
        Restored r = RestoreBuilder.build(snapshot(snap), current(cur.toByteArray()),
                EnumSet.of(RollbackSection.VITALS, RollbackSection.POSITION));
        assertThat(r.state().hasVitals()).isFalse();
        assertThat(r.state().getCurrency()).isEqualTo(cur.getCurrency());
        assertThat(r.assetsRestored()).isFalse();
        assertThat(r.currency()).isEmpty();
        assertThat(r.items()).isEmpty();
        assertThat(r.sceneConfigId()).isEqualTo(2002);
        assertThat(r.level()).isEqualTo(9);
    }

    @Test
    void 资产组_描述符里除朝向属性任务气血以外的全部段_新加的段缺省归资产组() {
        assertThat(RollbackSection.ASSET_FIELDS).contains(PlayerState.CURRENCY_FIELD_NUMBER, PlayerState.BAG_FIELD_NUMBER,
                PlayerState.PETS_FIELD_NUMBER, PlayerState.ASSET_LEDGER_FIELD_NUMBER);
        assertThat(RollbackSection.ASSET_FIELDS).doesNotContainAnyElementsOf(RollbackSection.NON_ASSET_FIELDS)
                .doesNotContainAnyElementsOf(RollbackSection.KEPT_FIELDS);
        assertThat(RollbackSection.ASSET_FIELDS.size() + RollbackSection.NON_ASSET_FIELDS.size() + RollbackSection.KEPT_FIELDS.size())
                .isEqualTo(PlayerState.getDescriptor().getFields().size());
    }

    /** 按（域, 水位）成对给出，域升序。 */
    private static InboxLedgerState inboxLedger(long... domainAndDecidedThrough) {
        InboxLedgerState.Builder ledger = InboxLedgerState.newBuilder();
        for (int i = 0; i < domainAndDecidedThrough.length; i += 2) {
            ledger.addCursors(InboxDomainCursorState.newBuilder().setDomain((int) domainAndDecidedThrough[i])
                    .setDecidedThroughSeq(domainAndDecidedThrough[i + 1]));
        }
        return ledger.build();
    }

    /** 同一个域出现两次，过不了校验。 */
    private static final InboxLedgerState DAMAGED_INBOX = inboxLedger(1, 1, 1, 2);

    private static final List<Set<RollbackSection>> ASSET_CHOICES =
            List.of(Set.<RollbackSection>of(), Set.of(RollbackSection.ASSETS));

    private static PlayerState snapshotWithInbox(InboxLedgerState inbox) {
        return RollbackJobSqlTest.snapshotState().toBuilder().setInboxLedger(inbox).build();
    }

    private static PlayerState currentWithInbox(InboxLedgerState inbox) {
        return RollbackJobSqlTest.currentState().toBuilder().setInboxLedger(inbox).build();
    }

    @Test
    void 收件箱账本逐域跟着效果走_处置域留现档_战斗与赠礼随资产回到快照_明细列出退掉的域() {
        PlayerState snap = snapshotWithInbox(inboxLedger(1, 4, 3, 5));
        PlayerState cur = currentWithInbox(inboxLedger(1, 9, 2, 3, 3, 8));
        for (Set<RollbackSection> sections : ASSET_CHOICES) {
            Restored r = RestoreBuilder.build(snapshot(snap), current(cur.toByteArray()), sections);
            assertThat(r.state().getInboxLedger()).as("战斗域在快照里没消费过，回到没有").isEqualTo(inboxLedger(1, 9, 3, 5));
            assertThat(r.detail()).containsEntry("inboxDecidedAfterSnapshot",
                    Map.of("2", List.of("0", "3"), "3", List.of("5", "8")));
        }
        // 快照没消费过、现档只处置过：只剩处置域
        PlayerState sanctioned = currentWithInbox(inboxLedger(1, 9));
        for (Set<RollbackSection> sections : ASSET_CHOICES) {
            Restored r = RestoreBuilder.build(snapshot(RollbackJobSqlTest.snapshotState()), current(sanctioned.toByteArray()), sections);
            assertThat(r.state().getInboxLedger()).isEqualTo(inboxLedger(1, 9));
            assertThat(r.detail()).containsEntry("inboxDecidedAfterSnapshot", Map.of());
        }
        // 快照处置过、现档没有（水位不会倒退，只在造数据时出现）：处置域以现档为准，剩下空账本就不留这一段
        Restored none = RestoreBuilder.build(snapshot(snapshotWithInbox(inboxLedger(1, 4))),
                current(RollbackJobSqlTest.currentState().toByteArray()), Set.of());
        assertThat(none.state().hasInboxLedger()).isFalse();
    }

    @Test
    void 收件箱账本损坏_用好的那一侧_两侧都坏留快照的() {
        for (Set<RollbackSection> sections : ASSET_CHOICES) {
            assertThat(RestoreBuilder.build(snapshot(snapshotWithInbox(inboxLedger(1, 4))),
                    current(currentWithInbox(DAMAGED_INBOX).toByteArray()), sections).state().getInboxLedger())
                    .as("现档坏了：整本用快照的，顺带修好").isEqualTo(inboxLedger(1, 4));
            assertThat(RestoreBuilder.build(snapshot(snapshotWithInbox(DAMAGED_INBOX)),
                    current(currentWithInbox(inboxLedger(1, 9, 3, 8)).toByteArray()), sections).state().getInboxLedger())
                    .as("快照坏了：没有水位可退，整本留现档").isEqualTo(inboxLedger(1, 9, 3, 8));
            assertThat(RestoreBuilder.build(snapshot(snapshotWithInbox(DAMAGED_INBOX)),
                    current(currentWithInbox(DAMAGED_INBOX).toByteArray()), sections).state().getInboxLedger())
                    .isEqualTo(DAMAGED_INBOX);
        }
    }

    @Test
    void 不动资产组时_收件箱账本与物品封锁原样留在现档() {
        PlayerState cur = currentWithInbox(inboxLedger(1, 9, 2, 3)).toBuilder()
                .setItemGainBlock(ItemGainBlockState.newBuilder().addBlockedItemConfigIds(200)).build();
        Restored r = RestoreBuilder.build(snapshot(snapshotWithInbox(inboxLedger(1, 4))), current(cur.toByteArray()),
                Set.of(RollbackSection.LEVEL, RollbackSection.FACING));
        assertThat(r.state().getInboxLedger()).isEqualTo(cur.getInboxLedger());
        assertThat(r.state().getItemGainBlock()).isEqualTo(cur.getItemGainBlock());
        assertThat(r.detail()).doesNotContainKey("inboxDecidedAfterSnapshot");
    }

    @Test
    void 物品封锁保留现档_整份与资产组同理_现档没有就不从快照带回() {
        PlayerState snap = RollbackJobSqlTest.snapshotState().toBuilder()
                .setItemGainBlock(ItemGainBlockState.newBuilder().addBlockedItemConfigIds(100)).build();
        PlayerState cur = RollbackJobSqlTest.currentState().toBuilder()
                .setItemGainBlock(ItemGainBlockState.newBuilder().addBlockedItemConfigIds(200)).build();
        for (Set<RollbackSection> sections : ASSET_CHOICES) {
            Restored r = RestoreBuilder.build(snapshot(snap), current(cur.toByteArray()), sections);
            assertThat(r.state().getItemGainBlock()).isEqualTo(cur.getItemGainBlock());
            assertThat(r.state().getBag()).isEqualTo(snap.getBag());
            assertThat(RestoreBuilder.build(snapshot(snap), current(RollbackJobSqlTest.currentState().toByteArray()), sections)
                    .state().hasItemGainBlock()).isFalse();
        }
    }

    private static BattleLedgerState battleLedger(long... battleIds) {
        BattleLedgerState.Builder b = BattleLedgerState.newBuilder();
        for (long id : battleIds) {
            b.addApplied(BattleLedgerEntry.newBuilder().setBattleId(id).setAppliedAtMs(1_700_000_000_000L + id));
        }
        return b.build();
    }

    /**
     * 审计 OPS-9 的回归：战斗结算账本（battle_ledger = 9）没有单独的分歧检查器（lead 裁决不建 AssetDivergenceChecker），靠的是它随资产组
     * <b>整段</b>回退——未销账的局回档后由待结算记录重投、相对快照恰好一次；已销账的局奖励随回档消失（scene-battle-spec S-11）。
     * 资产回到快照而账本留在现档（或反过来）就会重发 / 吞掉一局的奖励，所以两个方向、FULL 与 assets 都钉住。
     */
    @Test
    void 战斗结算账本随资产组整段回退_现档有快照没有则清掉_反向则带回_FULL与assets同理() {
        assertThat(RollbackSection.ASSET_FIELDS).contains(PlayerState.BATTLE_LEDGER_FIELD_NUMBER);
        PlayerState without = RollbackJobSqlTest.snapshotState();
        PlayerState with = RollbackJobSqlTest.currentState().toBuilder().setBattleLedger(battleLedger(71, 72)).build();

        for (Set<RollbackSection> sections : List.of(EnumSet.noneOf(RollbackSection.class),
                EnumSet.of(RollbackSection.ASSETS))) {
            // 现档有「已应用未销账」的局、快照没有：回档后账本为空（资产也回到那两局之前），待结算记录会重投
            Restored cleared = RestoreBuilder.build(snapshot(without), current(with.toByteArray()), sections);
            assertThat(cleared.state().hasBattleLedger()).as("sections=%s", sections).isFalse();
            assertThat(cleared.state().getCurrency().getBalancesList()).containsExactly(1000L, 0L);

            // 反向：快照里有、现档已销账清空：账本随资产一起带回（那一局的奖励已在快照的资产里，不能再发一次）
            PlayerState snapWith = without.toBuilder().setBattleLedger(battleLedger(71)).build();
            Restored restoredBack = RestoreBuilder.build(snapshot(snapWith),
                    current(RollbackJobSqlTest.currentState().toByteArray()), sections);
            assertThat(restoredBack.state().getBattleLedger()).as("sections=%s", sections).isEqualTo(battleLedger(71));

            // 两边都有、内容不同：整段取快照的，不合并
            Restored replaced = RestoreBuilder.build(snapshot(snapWith), current(with.toByteArray()), sections);
            assertThat(replaced.state().getBattleLedger()).as("sections=%s", sections).isEqualTo(battleLedger(71));
        }
    }

    @Test
    void 不动资产组的部分回档_战斗结算账本留现档() {
        PlayerState snap = RollbackJobSqlTest.snapshotState().toBuilder().setBattleLedger(battleLedger(71)).build();
        PlayerState cur = RollbackJobSqlTest.currentState().toBuilder().setBattleLedger(battleLedger(72, 73)).build();

        Restored r = RestoreBuilder.build(snapshot(snap), current(cur.toByteArray()),
                EnumSet.of(RollbackSection.LEVEL, RollbackSection.FACING));

        assertThat(r.state().getBattleLedger()).isEqualTo(battleLedger(72, 73));
        assertThat(r.state().getCurrency()).isEqualTo(cur.getCurrency());
    }

    @Test
    void 余额差夹到int64() {
        assertThat(RollbackWriter.signedDelta(0, -1L)).isEqualTo(Long.MAX_VALUE);
        assertThat(RollbackWriter.signedDelta(-1L, 0)).isEqualTo(Long.MIN_VALUE);
        assertThat(RollbackWriter.signedDelta(1500, 1000)).isEqualTo(-500);
        assertThat(List.of(RollbackWriter.signedDelta(5, 7))).containsExactly(2L);
    }
}
