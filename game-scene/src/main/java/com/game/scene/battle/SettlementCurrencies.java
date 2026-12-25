package com.game.scene.battle;

import com.game.proto.BattleCurrencyGain;
import com.game.proto.BattleSettlementData;
import com.game.scene.player.Wallet;
import java.util.HashSet;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * 一份结算里的货币（同 C++ {@code CollectSettlementCurrencyGains}）：{@code currency_gains} 非空就只认它、不再看旧的 {@code gold_gain}，
 * 为空才把 {@code gold_gain} 当流通银两。整笔判完才给结论，不产生任何副作用。
 *
 * @param gains 币种 → 数额，按币种号升序、可改；只收本版本认识的币种，结论不是 {@link Verdict#VALID} 时不可用
 */
public record SettlementCurrencies(Verdict verdict, SortedMap<Integer, Long> gains) {

    public enum Verdict {
        VALID,
        /**
         * 有本版本不认识的币种。battle 节点按同一张取值表校验奖励档，只可能来自更新版本的 battle 节点，本地续做永远不会成功：
         * 收件箱按版本错位停用该域。
         */
        UNKNOWN_CURRENCY,
        /** 同一币种出现两次，或数额超出 int64：在任何版本上都是坏载荷（所以排在「不认识」之前），整笔延后等人工。 */
        MALFORMED
    }

    public static SettlementCurrencies of(BattleSettlementData settlement) {
        SortedMap<Integer, Long> gains = new TreeMap<>();
        if (settlement.getCurrencyGainsCount() == 0) {
            long gold = settlement.getGoldGain();
            if (gold > 0L) {
                gains.put(Wallet.GOLD, gold);
            }
            return new SettlementCurrencies(gold < 0L ? Verdict.MALFORMED : Verdict.VALID, gains);
        }
        Set<Integer> seen = new HashSet<>();
        boolean unknown = false;
        for (BattleCurrencyGain gain : settlement.getCurrencyGainsList()) {
            int type = gain.getCurrencyType();
            if (gain.getAmount() < 0L || !seen.add(type)) {
                return new SettlementCurrencies(Verdict.MALFORMED, gains);
            }
            if (Integer.compareUnsigned(type, Wallet.TYPE_COUNT) >= 0) {
                unknown = true;
            } else {
                gains.put(type, gain.getAmount());
            }
        }
        return new SettlementCurrencies(unknown ? Verdict.UNKNOWN_CURRENCY : Verdict.VALID, gains);
    }
}
