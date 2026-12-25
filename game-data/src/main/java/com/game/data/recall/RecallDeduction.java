package com.game.data.recall;

import com.game.player.store.state.BagItemState;
import com.game.player.store.state.BagState;
import com.game.player.store.state.BattleReservationEntryState;
import com.game.player.store.state.CurrencyDebtState;
import com.game.player.store.state.CurrencyState;
import com.game.player.store.state.PlayerState;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 从一份存档里收回一种货币或一种物品：扣多少、动哪几个实例、欠款怎么挂。只算，不碰库。
 * 规则与 C++ 的 {@code AssetOpSystem} 批量回收（{@code asset_op_system.cpp} 的 ApplyCurrencyRecall / ApplyItemRecall）和
 * {@code CurrencySystem::AttachDebt} 相同。
 */
final class RecallDeduction {

    /** 差额可能在本版本读不懂的数据里：这一次一点不动，等版本追平再收。 */
    static final String VERSION_SKEW = "version_skew";
    /** 差额可能在战斗预留的道具里：这一次一点不动，等那一局结算后再收。 */
    static final String IN_BATTLE = "in_battle";

    private static final int INVENTORY = 0;
    /** 收物品的背包次序：行囊、仓库、临时格、装备栏（C++ RecallBagOrder）。 */
    private static final int[] BAG_ORDER = {INVENTORY, 1, 3, 2};

    /** 差额挂成欠款时写在欠款上的操作人与来由。 */
    record DebtNote(String operator, String reason) {
    }

    record BalanceChange(int type, long before, long after) {
    }

    record ItemChange(long itemUuid, long taken) {
    }

    /**
     * @param refusal {@link #VERSION_SKEW} / {@link #IN_BATTLE} = 这一次一点不动；null = 已算好
     * @param state   扣完的存档；什么都没动时就是传入的那份
     * @param taken   实际收回的数量
     * @param debt    挂成欠款的数量
     * @param balance 余额变化，没扣货币时为 null
     */
    record Result(String refusal, PlayerState state, long taken, long debt, BalanceChange balance, List<ItemChange> items) {

        boolean changed() {
            return taken != 0 || debt != 0;
        }

        private static Result nothing(PlayerState state) {
            return new Result(null, state, 0, 0, null, List.of());
        }

        private static Result refused(String why, PlayerState state) {
            return new Result(why, state, 0, 0, null, List.of());
        }
    }

    private RecallDeduction() {
    }

    /** 按计划里这名玩家的应收量算一次；预览与写回走同一个入口。{@code debtNote} 为 null 时差额只报告、不挂欠款。 */
    static Result of(RecallPlanner.Filter filter, boolean stackable, RecallPlanner.PlayerDue due, PlayerState state,
                     DebtNote debtNote, long nowSeconds) {
        return filter.currency() ? currency(state, filter.assetId(), due.amount(), debtNote, nowSeconds)
                : items(state, filter.assetId(), stackable, due.amount(),
                        due.sources().stream().map(RecallPlanner.Source::itemUuid).toList());
    }

    /** 收货币：余额不够收到 0 为止；差额挂成欠款之后，这种币以后的收入先还它。 */
    static Result currency(PlayerState state, int type, long owed, DebtNote debtNote, long nowSeconds) {
        CurrencyState wallet = state.getCurrency();
        long before = Integer.compareUnsigned(type, wallet.getBalancesCount()) < 0 ? wallet.getBalances(type) : 0;
        long taken = Long.compareUnsigned(before, owed) < 0 ? before : owed;
        CurrencyState.Builder next = wallet.toBuilder();
        long debt = 0;
        if (debtNote != null && taken < owed) {
            int at = 0;
            while (at < wallet.getDebtsCount() && Integer.compareUnsigned(wallet.getDebts(at).getCurrencyType(), type) < 0) {
                at++;
            }
            boolean exists = at < wallet.getDebtsCount() && wallet.getDebts(at).getCurrencyType() == type;
            CurrencyDebtState current = exists ? wallet.getDebts(at) : CurrencyDebtState.getDefaultInstance();
            if (!current.getUnknownFields().asMap().isEmpty()) {
                return Result.refused(VERSION_SKEW, state);
            }
            CurrencyDebtState merged = addDebt(current, type, owed - taken, debtNote, nowSeconds);
            if (merged != null) {
                debt = owed - taken;
                if (exists) {
                    next.setDebts(at, merged);
                } else {
                    next.addDebts(at, merged);
                }
            }
        }
        if (taken != 0) {
            next.setBalances(type, before - taken);
        }
        if (taken == 0 && debt == 0) {
            return Result.nothing(state);
        }
        return new Result(null, state.toBuilder().setCurrency(next).build(), taken, debt,
                taken == 0 ? null : new BalanceChange(type, before, before - taken), List.of());
    }

    /**
     * 新的一笔并进这种币已有的欠款。已过期的旧欠款先作废；冻结标志沿用；回收的欠款不过期，并进来之后整笔也不过期。
     * 总额越过 uint64 时返回 null，不挂。
     */
    private static CurrencyDebtState addDebt(CurrencyDebtState current, int type, long amount, DebtNote note, long nowSeconds) {
        boolean expired = current.getExpiresAt() != 0 && Long.compareUnsigned(nowSeconds, current.getExpiresAt()) >= 0;
        CurrencyDebtState base = expired ? CurrencyDebtState.getDefaultInstance() : current;
        long owed = base.getOwed() + amount;
        if (Long.compareUnsigned(owed, amount) < 0) {
            return null;
        }
        return base.toBuilder().setCurrencyType(type).setOwed(owed).setExpiresAt(0).setReason(note.reason())
                .setGmOperator(note.operator()).setCreatedAt(base.getCreatedAt() == 0 ? nowSeconds : base.getCreatedAt()).build();
    }

    /**
     * 收物品。可叠加的按数量跨背包收；不可叠加的只收流水点名的实例，不在了就是缺口，不拿别的实例顶替。
     *
     * @param named 源流水里的实例号，按流水先后
     */
    static Result items(PlayerState state, int configId, boolean stackable, long owed, Collection<Long> named) {
        List<BagItemState> items = state.getBag().getItemsList();
        List<List<Integer>> slots = new ArrayList<>();
        for (int ignored : BAG_ORDER) {
            slots.add(new ArrayList<>());
        }
        boolean unreadable = false;
        for (int i = 0; i < items.size(); i++) {
            BagItemState item = items.get(i);
            if (item.getConfigId() != configId) {
                continue;
            }
            int bag = orderOf(item.getBagType());
            if (bag < 0 || !item.getUnknownFields().asMap().isEmpty()) {
                unreadable = true;
            } else {
                slots.get(bag).add(i);
            }
        }
        long[] removable = new long[BAG_ORDER.length];
        long countable = 0;
        boolean held = false;
        for (int bag = 0; bag < BAG_ORDER.length; bag++) {
            for (int i : slots.get(bag)) {
                removable[bag] += size(items.get(i));
            }
            if (BAG_ORDER[bag] == INVENTORY) {
                long reserved = Math.min(reserved(state, configId), removable[bag]);
                held = reserved > 0;
                removable[bag] -= reserved;
            }
            countable += removable[bag];
        }
        if (countable < owed && unreadable) {
            return Result.refused(VERSION_SKEW, state);
        }
        if (countable < owed && held) {
            return Result.refused(IN_BATTLE, state);
        }

        long[] taken = new long[items.size()];
        long left = owed;
        if (stackable) {
            for (int bag = 0; bag < BAG_ORDER.length; bag++) {
                // 同一个包里先收绑定的、再按格子号（C++ ItemStore::DrainStacks）
                slots.get(bag).sort(Comparator.comparing((Integer i) -> !items.get(i).getBound())
                        .thenComparing(i -> items.get(i).getPos()));
                for (int i : slots.get(bag)) {
                    taken[i] = Math.min(Math.min(left, removable[bag]), size(items.get(i)));
                    removable[bag] -= taken[i];
                    left -= taken[i];
                }
            }
        } else {
            for (long uuid : new LinkedHashSet<>(named)) {
                for (int bag = 0; bag < BAG_ORDER.length && left > 0; bag++) {
                    int hit = indexOf(items, slots.get(bag), uuid);
                    if (hit >= 0 && removable[bag] > 0) {
                        taken[hit] = 1;
                        removable[bag]--;
                        left--;
                        break;
                    }
                }
            }
        }
        return left == owed ? Result.nothing(state) : withItemsTaken(state, items, taken, owed - left);
    }

    private static Result withItemsTaken(PlayerState state, List<BagItemState> items, long[] taken, long total) {
        BagState.Builder bag = state.getBag().toBuilder().clearItems();
        List<ItemChange> changes = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            BagItemState item = items.get(i);
            if (taken[i] == 0) {
                bag.addItems(item);
                continue;
            }
            changes.add(new ItemChange(item.getItemUuid(), taken[i]));
            long rest = size(item) - taken[i];
            if (rest > 0) {
                bag.addItems(item.toBuilder().setStackSize((int) rest));
            }
        }
        return new Result(null, state.toBuilder().setBag(bag).build(), total, 0, null, changes);
    }

    private static int indexOf(List<BagItemState> items, List<Integer> slots, long uuid) {
        for (int i : slots) {
            if (items.get(i).getItemUuid() == uuid && size(items.get(i)) == 1) {
                return i;
            }
        }
        return -1;
    }

    private static int orderOf(int bagType) {
        for (int i = 0; i < BAG_ORDER.length; i++) {
            if (BAG_ORDER[i] == bagType) {
                return i;
            }
        }
        return -1;
    }

    private static long size(BagItemState item) {
        return Integer.toUnsignedLong(item.getStackSize());
    }

    /** 各局战斗预留的这种道具合计；越过 int64 按最大值。 */
    private static long reserved(PlayerState state, int configId) {
        long sum = 0;
        for (BattleReservationEntryState entry : state.getBattleReservations().getEntriesList()) {
            long count = entry.getItemsOrDefault(configId, 0);
            sum = count < 0 || sum + count < 0 ? Long.MAX_VALUE : sum + count;
        }
        return sum;
    }
}
