package com.game.battle.engine;

import com.game.proto.BattleCurrencyGain;
import com.game.proto.BattleRandomItemReward;
import com.game.proto.BattleRewardConfig;
import com.game.proto.BattleRewardProfile;
import com.game.proto.BattleSettlementData;
import com.game.proto.common.base.CurrencyType;
import com.game.table.ItemTable;
import com.game.table.load.TableLoadException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.IntFunction;

/**
 * PVE 每局固定奖励档：校验、选档与终局抽取（基线 {@code table_battle_data_provider.cpp:52-157} 与
 * {@code turn_battle_engine.cpp} 的 {@code IsValidRewardProfile} / {@code RollRewards}；规格 §6.5）。
 *
 * <p>一份配置启动时校验一次、建一个实例，不可变、线程安全。经验、货币与抽取次数是「每局每名合格玩家一份」，
 * 与人数、怪物数、击杀数都无关；{@code Monster} 表的 exp_reward / gold_reward / drop 三列不参与结算。
 */
final class BattleRewards {

    private static final int MAX_PROFILES = 256;
    private static final int MAX_STRATEGY_KEY_BYTES = 64;
    private static final int MAX_ITEM_DRAWS = 100;
    private static final int MAX_RANDOM_ITEMS = 256;
    private static final long UINT32_MAX = 0xFFFFFFFFL;

    private static final Key DEFAULT_PROFILE = new Key(0, "");

    private record Key(int battleConfigId, String strategyKey) {
    }

    private final Map<Key, BattleRewardProfile> profiles = new HashMap<>();

    /**
     * @param items 配置表的道具行查询，用来核对奖励里引用的道具
     * @throws TableLoadException 配置不合法（档数、重复档、币种、道具、缺默认档），原因写在消息里
     */
    BattleRewards(BattleRewardConfig config, IntFunction<Optional<ItemTable>> items) {
        if (config.getProfilesCount() == 0 || config.getProfilesCount() > MAX_PROFILES) {
            throw new TableLoadException("battle reward config must have 1.." + MAX_PROFILES + " profiles");
        }
        for (BattleRewardProfile profile : config.getProfilesList()) {
            String problem = problemOf(profile, items);
            if (problem == null && profiles.put(new Key(profile.getBattleConfigId(), profile.getStrategyKey()), profile) != null) {
                problem = "duplicate profile";
            }
            if (problem != null) {
                throw new TableLoadException("battle reward config rejected: battle_config_id="
                        + Integer.toUnsignedString(profile.getBattleConfigId())
                        + " strategy_key=\"" + profile.getStrategyKey() + "\": " + problem);
            }
        }
        // 没单独配置的副本必须有明确的默认档：缺了不能悄悄退回逐怪发奖
        if (!profiles.containsKey(DEFAULT_PROFILE)) {
            throw new TableLoadException("battle reward config missing default profile (0, \"\")");
        }
    }

    /**
     * 本副本的通用档，没单独配置就用默认档。带策略键的档只校验、不选用：基线的 {@code SelectRewardStrategy} 目前恒选通用档，
     * 按战斗行为选档的规则定下来之后再接。
     */
    BattleRewardProfile find(int battleConfigId) {
        BattleRewardProfile profile = profiles.get(new Key(battleConfigId, ""));
        return profile != null ? profile : profiles.get(DEFAULT_PROFILE);
    }

    /**
     * 一份奖励档哪里不合法；合法返回 null。装载时逐档校验，引擎开局时对要冻结的那一档再查一遍
     * （{@code IsValidRewardProfile}：兜住别的数据源，避免溢出与无界抽取）。
     */
    static String problemOf(BattleRewardProfile profile, IntFunction<Optional<ItemTable>> items) {
        long draws = Integer.toUnsignedLong(profile.getItemDraws());
        if (profile.getStrategyKeyBytes().size() > MAX_STRATEGY_KEY_BYTES || draws > MAX_ITEM_DRAWS
                || profile.getRandomItemsCount() > MAX_RANDOM_ITEMS || (draws > 0 && profile.getRandomItemsCount() == 0)) {
            return "invalid strategy_key, item_draws or random_items size";
        }
        Set<Integer> currencyTypes = new HashSet<>();
        for (BattleCurrencyGain currency : profile.getCurrenciesList()) {
            // 金额按 uint64 解释，超过 int64 上限在 Java 里就是负数
            if (CurrencyType.forNumber(currency.getCurrencyType()) == null || currency.getAmount() < 0
                    || !currencyTypes.add(currency.getCurrencyType())) {
                return "invalid currency entry, currency_type=" + Integer.toUnsignedString(currency.getCurrencyType());
            }
        }
        Set<Integer> itemIds = new HashSet<>();
        for (BattleRandomItemReward item : profile.getRandomItemsList()) {
            Optional<ItemTable> row = items.apply(item.getItemTableId());
            if (item.getItemTableId() == 0 || row.isEmpty() || row.get().getMaxStackSize() == 0
                    || item.getCount() == 0 || item.getWeight() == 0 || !itemIds.add(item.getItemTableId())
                    || Integer.toUnsignedLong(item.getCount()) * draws > UINT32_MAX) {
                return "unknown or invalid item_table_id=" + Integer.toUnsignedString(item.getItemTableId());
            }
        }
        return null;
    }

    /**
     * 把一名玩家的奖励写进他的结算累积（{@code RollRewards} 的循环体）：经验与货币照抄，gold_gain 恒为 0；道具有放回抽
     * {@code item_draws} 次，同种汇总、按道具号升序输出。随机源由战斗种子与 player_id 混合而来，独立于战斗 RNG：
     * 抽多少次都不影响战斗，也与队友、遍历次序无关。
     */
    static void grant(BattleRewardProfile profile, long battleSeed, long playerId, BattleSettlementData.Builder settlement) {
        settlement.setExpGain(profile.getExpGain()).setGoldGain(0)
                .clearCurrencyGains().addAllCurrencyGains(profile.getCurrenciesList());
        long totalWeight = 0;
        for (BattleRandomItemReward item : profile.getRandomItemsList()) {
            totalWeight += Integer.toUnsignedLong(item.getWeight());
        }
        MersenneTwister64 rng = new MersenneTwister64(mix(battleSeed ^ mix(playerId)));
        NavigableMap<Integer, Long> counts = new TreeMap<>(Integer::compareUnsigned);
        for (int draw = 0; draw < profile.getItemDraws(); draw++) {
            long roll = randomIndex(rng, totalWeight);
            for (BattleRandomItemReward item : profile.getRandomItemsList()) {
                long weight = Integer.toUnsignedLong(item.getWeight());
                if (roll < weight) {
                    counts.merge(item.getItemTableId(), Integer.toUnsignedLong(item.getCount()), Long::sum);
                    break;
                }
                roll -= weight;
            }
        }
        counts.forEach((itemId, count) -> settlement.addItemsGainedBuilder().setItemTableId(itemId).setCount(count));
    }

    /** 固定的 SplitMix64 混合（{@code MixRewardSeed}）。 */
    private static long mix(long value) {
        value += 0x9e3779b97f4a7c15L;
        value = (value ^ (value >>> 30)) * 0xbf58476d1ce4e5b9L;
        value = (value ^ (value >>> 27)) * 0x94d049bb133111ebL;
        return value ^ (value >>> 31);
    }

    /** {@code [0, count)} 均匀取一个，拒绝取模偏差（{@code RewardRandomIndex}）；count 由校验保证非零。 */
    private static long randomIndex(MersenneTwister64 rng, long count) {
        long threshold = Long.remainderUnsigned(-count, count);
        long value;
        do {
            value = rng.next();
        } while (Long.compareUnsigned(value, threshold) < 0);
        return Long.remainderUnsigned(value, count);
    }
}
