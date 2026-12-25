package com.game.data.recall;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.data.recall.RecallDeduction.DebtNote;
import com.game.data.recall.RecallDeduction.ItemChange;
import com.game.data.recall.RecallDeduction.Result;
import com.game.player.store.state.BagItemState;
import com.game.player.store.state.BagState;
import com.game.player.store.state.BattleReservationBookState;
import com.game.player.store.state.BattleReservationEntryState;
import com.game.player.store.state.CurrencyDebtState;
import com.game.player.store.state.CurrencyState;
import com.game.player.store.state.PlayerState;
import com.google.protobuf.UnknownFieldSet;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 回收的扣减规则，取值与 C++ 的 ApplyCurrencyRecall / ApplyItemRecall / AttachDebt 对照。 */
class RecallDeductionTest {

    private static final long NOW = 1_800_000_000L;
    private static final DebtNote NOTE = new DebtNote("ops", "gm_recall op=9");
    private static final UnknownFieldSet NEWER_FIELD = UnknownFieldSet.newBuilder()
            .addField(900, UnknownFieldSet.Field.newBuilder().addVarint(1).build()).build();

    private static PlayerState wallet(long balance, CurrencyDebtState... debts) {
        return PlayerState.newBuilder().setCurrency(CurrencyState.newBuilder().addBalances(5).addBalances(balance)
                .addAllDebts(List.of(debts))).build();
    }

    private static CurrencyDebtState debt(int type, long owed) {
        return CurrencyDebtState.newBuilder().setCurrencyType(type).setOwed(owed).setPaid(3).setFrozen(true).setReason("旧")
                .setGmOperator("gm").setCreatedAt(100).build();
    }

    private static BagItemState item(long uuid, int bagType, int pos, int size, boolean bound) {
        return BagItemState.newBuilder().setItemUuid(uuid).setConfigId(501).setBagType(bagType).setPos(pos).setStackSize(size)
                .setBound(bound).build();
    }

    private static PlayerState bag(BagItemState... items) {
        return PlayerState.newBuilder().setBag(BagState.newBuilder().addAllItems(List.of(items))).build();
    }

    @Test
    void 货币够就扣够_不够收到零为止_只报告时不挂欠款() {
        Result enough = RecallDeduction.currency(wallet(120), 1, 100, null, NOW);
        assertThat(enough.taken()).isEqualTo(100);
        assertThat(enough.state().getCurrency().getBalancesList()).containsExactly(5L, 20L);
        assertThat(enough.balance()).isEqualTo(new RecallDeduction.BalanceChange(1, 120, 20));

        Result shortOf = RecallDeduction.currency(wallet(120), 1, 190, null, NOW);
        assertThat(shortOf.taken()).isEqualTo(120);
        assertThat(shortOf.debt()).isZero();
        assertThat(shortOf.state().getCurrency().getDebtsList()).isEmpty();

        Result neverHeld = RecallDeduction.currency(wallet(120), 3, 10, null, NOW);
        assertThat(neverHeld.changed()).as("没有这种币的余额槽").isFalse();
    }

    @Test
    void 差额挂欠款_并进已有的_保留已还与冻结_按币种升序() {
        Result fresh = RecallDeduction.currency(wallet(120, debt(0, 1), debt(2, 1)), 1, 190, NOTE, NOW);
        assertThat(fresh.taken()).isEqualTo(120);
        assertThat(fresh.debt()).isEqualTo(70);
        assertThat(fresh.state().getCurrency().getDebtsList()).extracting(CurrencyDebtState::getCurrencyType)
                .containsExactly(0, 1, 2);
        assertThat(fresh.state().getCurrency().getDebts(1)).isEqualTo(CurrencyDebtState.newBuilder().setCurrencyType(1)
                .setOwed(70).setReason("gm_recall op=9").setGmOperator("ops").setCreatedAt(NOW).build());

        Result merged = RecallDeduction.currency(
                wallet(0, debt(1, 40).toBuilder().setExpiresAt(NOW + 1).build()), 1, 10, NOTE, NOW);
        CurrencyDebtState after = merged.state().getCurrency().getDebts(0);
        assertThat(merged.balance()).as("一分没扣，没有余额流水").isNull();
        assertThat(after.getOwed()).isEqualTo(50);
        assertThat(after.getPaid()).isEqualTo(3);
        assertThat(after.getFrozen()).isTrue();
        assertThat(after.getCreatedAt()).isEqualTo(100);
        assertThat(after.getExpiresAt()).as("并进不过期的欠款后整笔不过期").isZero();

        Result expired = RecallDeduction.currency(
                wallet(0, debt(1, 40).toBuilder().setExpiresAt(NOW).build()), 1, 10, NOTE, NOW);
        assertThat(expired.state().getCurrency().getDebts(0).getOwed()).as("过期的旧欠款作废").isEqualTo(10);
    }

    @Test
    void 欠款里有读不懂的字段就一分不动_总额溢出时不挂_差额仍是缺口() {
        CurrencyDebtState newer = debt(1, 40).toBuilder().setUnknownFields(NEWER_FIELD).build();
        PlayerState state = wallet(120, newer);
        Result refused = RecallDeduction.currency(state, 1, 190, NOTE, NOW);
        assertThat(refused.refusal()).isEqualTo(RecallDeduction.VERSION_SKEW);
        assertThat(refused.state()).isSameAs(state);
        assertThat(RecallDeduction.currency(state, 1, 100, NOTE, NOW).refusal()).as("余额够，用不到欠款").isNull();

        Result overflow = RecallDeduction.currency(wallet(120, debt(1, -5)), 1, 190, NOTE, NOW);
        assertThat(overflow.taken()).isEqualTo(120);
        assertThat(overflow.debt()).isZero();
        assertThat(overflow.state().getCurrency().getDebts(0).getOwed()).isEqualTo(-5);
    }

    @Test
    void 可叠加的按行囊仓库临时格装备栏的次序收_同一个包先收绑定的() {
        PlayerState state = bag(item(1, 2, 0, 5, false), item(2, 3, 0, 5, false), item(3, 1, 0, 5, false),
                item(4, 0, 0, 5, false), item(5, 0, 7, 5, true));

        Result r = RecallDeduction.items(state, 501, true, 18, List.of(999L));

        assertThat(r.taken()).isEqualTo(18);
        assertThat(r.items()).containsExactlyInAnyOrder(new ItemChange(5, 5), new ItemChange(4, 5), new ItemChange(3, 5),
                new ItemChange(2, 3));
        assertThat(r.state().getBag().getItemsList()).extracting(BagItemState::getItemUuid, BagItemState::getStackSize)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(1L, 5), org.assertj.core.groups.Tuple.tuple(2L, 2));
        assertThat(RecallDeduction.items(state, 501, true, 6, List.of()).items())
                .containsExactlyInAnyOrder(new ItemChange(5, 5), new ItemChange(4, 1));
    }

    @Test
    void 不可叠加的只收点名的实例_不在了就是缺口_同名的别的实例不动() {
        PlayerState state = bag(item(1, 0, 0, 1, false), item(2, 2, 0, 1, false), item(3, 0, 1, 1, false));

        Result r = RecallDeduction.items(state, 501, false, 3, List.of(2L, 99L, 2L));

        assertThat(r.taken()).isEqualTo(1);
        assertThat(r.items()).containsExactly(new ItemChange(2, 1));
        assertThat(r.state().getBag().getItemsList()).extracting(BagItemState::getItemUuid).containsExactly(1L, 3L);
        assertThat(RecallDeduction.items(state, 777, false, 1, List.of(1L)).changed()).as("配置号对不上").isFalse();
    }

    @Test
    void 战斗预留的道具不收_不够时整个不动_够时只收没预留的() {
        PlayerState state = bag(item(1, 0, 0, 10, false), item(2, 1, 0, 2, false)).toBuilder()
                .setBattleReservations(BattleReservationBookState.newBuilder().addEntries(
                        BattleReservationEntryState.newBuilder().setBattleId(7).putItems(501, 4)))
                .build();

        assertThat(RecallDeduction.items(state, 501, true, 9, List.of()).refusal()).isEqualTo(RecallDeduction.IN_BATTLE);
        Result r = RecallDeduction.items(state, 501, true, 8, List.of());
        assertThat(r.items()).containsExactlyInAnyOrder(new ItemChange(1, 6), new ItemChange(2, 2));
        assertThat(r.state().getBag().getItems(0).getStackSize()).as("留下预留的四个").isEqualTo(4);
    }

    @Test
    void 差额可能在读不懂的背包或道具里时整个不动_够时照收() {
        PlayerState unknownBag = bag(item(1, 0, 0, 3, false), item(2, 9, 0, 3, false));
        assertThat(RecallDeduction.items(unknownBag, 501, true, 4, List.of()).refusal()).isEqualTo(RecallDeduction.VERSION_SKEW);
        assertThat(RecallDeduction.items(unknownBag, 501, true, 3, List.of()).taken()).isEqualTo(3);

        PlayerState newerItem = bag(item(1, 0, 0, 3, false).toBuilder().setUnknownFields(NEWER_FIELD).build());
        assertThat(RecallDeduction.items(newerItem, 501, true, 1, List.of()).refusal()).isEqualTo(RecallDeduction.VERSION_SKEW);
    }
}
