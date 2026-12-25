package com.game.scene.inbox;

import com.game.proto.player_inbox.CosmeticGiftCreditPayload;
import com.game.proto.player_inbox.CosmeticGiftRefundPayload;
import com.game.proto.player_inbox.CosmeticGiftRevokePayload;
import com.game.proto.player_inbox.GmCurrencyGainPayload;
import com.game.proto.player_inbox.GmItemGainPayload;
import com.game.proto.player_inbox.PlayerInboxDomain;
import com.game.proto.player_inbox.PlayerInboxDomainSpec;
import com.game.proto.player_inbox.PlayerInboxMessageType;
import com.game.proto.player_inbox.PlayerInboxPlayerInboxOuterClass;
import com.game.proto.player_inbox.PlayerInboxTypeSpec;
import com.game.scene.appearance.CosmeticGiftService;
import com.game.scene.bag.BagService;
import com.game.scene.battle.PlayerBattleService;
import com.game.scene.battle.SettlementCurrencies;
import com.game.scene.currency.CurrencyService;
import com.game.scene.metrics.SceneBattleMetrics.SettlementResult;
import com.game.scene.player.Bag;
import com.game.scene.player.NewerVersionFields;
import com.game.scene.player.Wallet;
import com.game.scene.world.ScenePlayer;
import com.game.table.PlayerInboxErrorTip;
import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors.EnumValueDescriptor;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.BiFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 本二进制消费哪些域、每种类型由谁执行（mmorpg C++ {@code player_inbox_registry}，设计 §3.2、§7.6）。
 * 域规格（是否要求非战斗）从同步来的契约 proto 枚举选项读；执行器表是一张按类型平铺的表（不用宏 / 反射生成），{@link #selfCheck} 双向核对。
 *
 * <p>GM 处置与好友赠礼的载荷统一由 {@link #typed} 解开：解不开记 REJECTED(PayloadInvalid)；带本版本不认识的字段按版本错位停用该域——
 * 照常执行会丢掉新字段的含义，还会记成已生效。战斗结算（{@link #battleSettlement}）的结局只有 APPLIED / DEFER / 版本错位三种，没有 REJECTED：
 * 永久终局只能由真实应用终结。
 *
 * <p>挂欠款（{@code GM_ATTACH_CURRENCY_DEBT}）在 v1 不开放（收件箱入箱启动即拒，PARITY 第 ⑪ 条），这里也没有它的执行器：万一收到（版本错位），
 * 按「本二进制不认识的类型」在这一条停下、停用该域、不记 REJECTED，运维挂 VOID 即可解开——欠款的合并语义、撤销类型与单笔上限一起做完之后再补
 * （同 mmorpg 解禁顺序）。
 */
public final class InboxConsumers {

    private static final Logger log = LoggerFactory.getLogger(InboxConsumers.class);

    /** 执行器的结局。 */
    public sealed interface ExecResult permits Applied, Rejected, Deferred, VersionSkew {
    }

    /** 已生效：记 APPLIED。 */
    public record Applied() implements ExecResult {
    }

    /** 确定性拒绝（参数 / 状态不可能成功）：记 REJECTED(reason)。GM 域认识的类型但载荷解码失败按 REJECTED(kPlayerInboxPayloadInvalid)。 */
    public record Rejected(int reason) implements ExecResult {
    }

    /**
     * 暂时做不了（会随状态变化自愈，不能钉成终态）：在这一条停下，剩下的本地退避后续做（{@code inbox_deferred reason=executor_defer}）。
     * GM 域不会返回它；战斗域在交出冻结、金币溢出、持久组件暂不可写等情况下返回它，赠礼域在通知信的请求号暂取不到、资产冻结时返回它。
     *
     * @param reason 提示码，没有就是 0；{@link Bag#NO_SPACE} = 背包放不下，玩家腾出格子时马上再试（{@link InboxService#onBagSpaceFreed}）
     * @param cause  低基数的原因标签，只进 WARN 日志（例如战斗结算的 {@code deferred_frozen} / {@code deferred_currency} / {@code deferred_ledger}）
     */
    public record Deferred(int reason, String cause) implements ExecResult {
        public Deferred {
            cause = cause == null || cause.isBlank() ? "unspecified" : cause;
        }
    }

    /**
     * 版本错位（同 mmorpg C++ {@code PlayerInboxExecKind::kVersionSkew}）：载荷本二进制解不开或带本版本不认识的字段，本地重试永远不会成功。
     * 与「不认识的类型」同口径：在这一条停下、不记账、不确认这一条，停用该域（{@code inbox_halted reason=version_skew}），已定前缀照常确认；
     * 绝不能当成终态的 REJECTED，也不走 DEFER 的本地续做——这一行留在服务端 PENDING，实例在新版本节点上重建后重拉。
     */
    public record VersionSkew(int reason) implements ExecResult {
    }

    /** 执行一条新条目（场景逻辑线程上；效果与记账在同一个任务里）。 */
    @FunctionalInterface
    public interface Executor {
        ExecResult execute(ScenePlayer player, ByteString payload);
    }

    /** 一个消费域的规则。 */
    public record DomainRule(int domain, boolean requiresOutOfBattle) {
    }

    static final int PAYLOAD_INVALID = PlayerInboxErrorTip.player_inbox_error.kPlayerInboxPayloadInvalid_VALUE;

    private final Map<PlayerInboxMessageType, Executor> executors;
    private final Map<Integer, DomainRule> domains;
    private final String brokenDetail;

    private InboxConsumers(Map<PlayerInboxMessageType, Executor> executors) {
        this.executors = Collections.unmodifiableMap(new EnumMap<>(executors));
        TreeMap<Integer, DomainRule> rules = new TreeMap<>(Integer::compareUnsigned);
        String broken = null;
        for (PlayerInboxMessageType type : executors.keySet()) {
            PlayerInboxTypeSpec spec = typeSpec(type);
            if (spec == null) {
                broken = "类型 " + type + " 有执行器却没有 (OptionPlayerInboxType) 规格";
                break;
            }
            PlayerInboxDomainSpec domainSpec = domainSpec(spec.getDomain());
            if (domainSpec == null) {
                broken = "类型 " + type + " 的域 " + spec.getDomain() + " 没有 (OptionPlayerInboxDomain) 规格";
                break;
            }
            rules.put(spec.getDomainValue(), new DomainRule(spec.getDomainValue(), domainSpec.getRequiresOutOfBattle()));
        }
        if (broken == null && rules.isEmpty()) {
            broken = "没有任何消费域";
        }
        this.domains = Collections.unmodifiableMap(rules);
        this.brokenDetail = broken;
    }

    /** GM 处置域里的货币部分（封锁 / 解封货币获取 1/2）。 */
    public static InboxConsumers gmSanction(CurrencyService currency) {
        Objects.requireNonNull(currency, "currency");
        Map<PlayerInboxMessageType, Executor> table = new EnumMap<>(PlayerInboxMessageType.class);
        table.put(PlayerInboxMessageType.PLAYER_INBOX_MSG_GM_BLOCK_CURRENCY_GAIN,
                typed(GmCurrencyGainPayload.parser(), (player, payload) -> gain(currency, player, payload, true)));
        table.put(PlayerInboxMessageType.PLAYER_INBOX_MSG_GM_UNBLOCK_CURRENCY_GAIN,
                typed(GmCurrencyGainPayload.parser(), (player, payload) -> gain(currency, player, payload, false)));
        return new InboxConsumers(table);
    }

    /** GM 处置域（货币获取 1/2 + 物品获取 5/6）。 */
    public static InboxConsumers gmSanction(CurrencyService currency, BagService bags) {
        Objects.requireNonNull(bags, "bags");
        Map<PlayerInboxMessageType, Executor> table = new EnumMap<>(gmSanction(currency).executors);
        table.put(PlayerInboxMessageType.PLAYER_INBOX_MSG_GM_BLOCK_ITEM_GAIN,
                typed(GmItemGainPayload.parser(), (player, payload) -> itemGain(bags, player, payload, true)));
        table.put(PlayerInboxMessageType.PLAYER_INBOX_MSG_GM_UNBLOCK_ITEM_GAIN,
                typed(GmItemGainPayload.parser(), (player, payload) -> itemGain(bags, player, payload, false)));
        return new InboxConsumers(table);
    }

    /**
     * 生产装配：GM 处置域（1/2/5/6）、战斗结算域（4）、好友赠礼域（入账 7、退款 8、撤回 9）。
     *
     * @param gifts null = 外观或旅行通行证没有装配，这个节点不消费赠礼域
     */
    public static InboxConsumers production(CurrencyService currency, BagService bags, PlayerBattleService battle,
                                            CosmeticGiftService gifts) {
        Map<PlayerInboxMessageType, Executor> table = new EnumMap<>(gmSanction(currency, bags).executors);
        table.put(PlayerInboxMessageType.PLAYER_INBOX_MSG_BATTLE_SETTLEMENT, (player, payload) -> battleSettlement(battle, player, payload));
        if (gifts != null) {
            table.put(PlayerInboxMessageType.PLAYER_INBOX_MSG_COSMETIC_GIFT_CREDIT,
                    typed(CosmeticGiftCreditPayload.parser(), gifts::applyCredit));
            table.put(PlayerInboxMessageType.PLAYER_INBOX_MSG_COSMETIC_GIFT_REFUND,
                    typed(CosmeticGiftRefundPayload.parser(), gifts::applyRefund));
            table.put(PlayerInboxMessageType.PLAYER_INBOX_MSG_COSMETIC_GIFT_REVOKE,
                    typed(CosmeticGiftRevokePayload.parser(), gifts::applyRevoke));
        }
        return new InboxConsumers(table);
    }

    /** 先按类型解开载荷再交给业务：解不开 → REJECTED(PayloadInvalid)；带本版本不认识的字段 → 版本错位（同 C++ 执行前的 {@code CarriesNewerFields}）。 */
    private static <M extends Message> Executor typed(Parser<M> parser, BiFunction<ScenePlayer, M, ExecResult> apply) {
        return (player, payload) -> {
            M decoded;
            try {
                decoded = parser.parseFrom(payload);
            } catch (InvalidProtocolBufferException invalid) {
                return new Rejected(PAYLOAD_INVALID);
            }
            return NewerVersionFields.carriedBy(decoded) ? new VersionSkew(PAYLOAD_INVALID) : apply.apply(player, decoded);
        };
    }

    /** 战斗结算载荷的上限（同 game-inbox 规格与 game-match 的个人终局 16 KiB 上限，同 C++ {@code ApplyInboxSettlement}）。 */
    static final int BATTLE_PAYLOAD_MAX_BYTES = 16 * 1024;

    /**
     * 战斗结算（同 mmorpg C++ {@code PlayerBattleSystem::ApplyInboxSettlement}）。战斗结局只能是 APPLIED，执行器绝不返回 REJECTED：
     * <ul>
     *   <li>载荷超限、解码失败、带（含嵌套的）未知字段、结局不是已结束的合法枚举、带本版本不认识的币种 → {@link VersionSkew}：
     *       本二进制永远解不对，停用该域，留待新版本节点；</li>
     *   <li>应用返回非 APPLIED（交出冻结、金币溢出、持久组件暂不可写……）→ {@link Deferred}，cause 是结算结论的指标口径，退避后续做。</li>
     * </ul>
     */
    static ExecResult battleSettlement(PlayerBattleService battle, ScenePlayer player, ByteString payload) {
        if (payload.size() > BATTLE_PAYLOAD_MAX_BYTES) {
            return new VersionSkew(PAYLOAD_INVALID);
        }
        com.game.proto.BattleSettlementData settlement;
        try {
            settlement = com.game.proto.BattleSettlementData.parseFrom(payload);
        } catch (InvalidProtocolBufferException invalid) {
            return new VersionSkew(PAYLOAD_INVALID);
        }
        com.game.proto.eBattleOutcome outcome = settlement.getOutcome();
        if (NewerVersionFields.carriedBy(settlement) || outcome == com.game.proto.eBattleOutcome.UNRECOGNIZED
                || outcome == com.game.proto.eBattleOutcome.BATTLE_OUTCOME_ONGOING) {
            return new VersionSkew(PAYLOAD_INVALID);
        }
        if (outcome != com.game.proto.eBattleOutcome.BATTLE_OUTCOME_VOID
                && SettlementCurrencies.of(settlement).verdict() == SettlementCurrencies.Verdict.UNKNOWN_CURRENCY) {
            log.warn("metric=persist_version_skew where=battle_currency player={} battle_id={}; "
                            + "settlement carries a currency unknown to this version, halting the battle settlement domain",
                    Long.toUnsignedString(player.playerId()), Long.toUnsignedString(settlement.getBattleId()));
            return new VersionSkew(PAYLOAD_INVALID);
        }
        var result = battle.applyInbox(player, settlement);
        if (result.outcome() == com.game.scene.battle.BattleSettlementService.Outcome.APPLIED) {
            return new Applied();
        }
        return new Deferred(result.reason() == SettlementResult.DEFERRED_BAG_FULL ? Bag.NO_SPACE : 0,
                result.reason().name().toLowerCase(Locale.ROOT));
    }

    /** 任意执行器表（单测用）。 */
    public static InboxConsumers of(Map<PlayerInboxMessageType, Executor> executors) {
        return new InboxConsumers(executors);
    }

    /**
     * 注册表自检：null = 通过；否则是 {@code metric=inbox_registry_broken} 的 detail，整个节点停用消费（不阻断启动：收件箱停用只是延迟处置）。
     */
    public String selfCheck() {
        return brokenDetail;
    }

    /** 本二进制消费的域（按域号升序）。 */
    public List<Integer> consumerDomains() {
        return brokenDetail != null ? List.of() : List.copyOf(new ArrayList<>(domains.keySet()));
    }

    /** 某个消费域的规则；不是消费域为 null。 */
    public DomainRule rule(int domain) {
        return domains.get(domain);
    }

    /** 执行器：本二进制不认识的类型、或类型不属于本域，返回 null（调用方停用该域，不记 REJECTED）。 */
    public Executor executor(int msgType, int domain) {
        PlayerInboxMessageType type = PlayerInboxMessageType.forNumber(msgType);
        if (type == null) {
            return null;
        }
        Executor executor = executors.get(type);
        if (executor == null) {
            return null;
        }
        PlayerInboxTypeSpec spec = typeSpec(type);
        return spec != null && spec.getDomainValue() == domain ? executor : null;
    }

    /** 类型名（日志用）。 */
    public static String typeName(int msgType) {
        PlayerInboxMessageType type = PlayerInboxMessageType.forNumber(msgType);
        return type == null ? Integer.toUnsignedString(msgType) : type.name();
    }

    static PlayerInboxTypeSpec typeSpec(PlayerInboxMessageType type) {
        EnumValueDescriptor value = type.getValueDescriptor();
        return value.getOptions().hasExtension(PlayerInboxPlayerInboxOuterClass.optionPlayerInboxType)
                ? value.getOptions().getExtension(PlayerInboxPlayerInboxOuterClass.optionPlayerInboxType) : null;
    }

    static PlayerInboxDomainSpec domainSpec(PlayerInboxDomain domain) {
        if (domain == null || domain == PlayerInboxDomain.UNRECOGNIZED || domain == PlayerInboxDomain.PLAYER_INBOX_DOMAIN_UNSPECIFIED) {
            return null;
        }
        EnumValueDescriptor value = domain.getValueDescriptor();
        return value.getOptions().hasExtension(PlayerInboxPlayerInboxOuterClass.optionPlayerInboxDomain)
                ? value.getOptions().getExtension(PlayerInboxPlayerInboxOuterClass.optionPlayerInboxDomain) : null;
    }

    /**
     * 封锁 / 解封货币获取（同 mmorpg {@code GmSanctionInboxExecutor::Block/UnblockCurrencyGain}）：经 {@link CurrencyService} 改封禁名单
     * （已封锁 / 没封锁都幂等成功），原语的非 0 码一律 REJECTED。Java 的钱包随实例恒在，不会因组件缺失 DEFER。
     *
     * <p>币种本二进制不认识时是版本错位，不是拒绝：入箱侧按同一张取值表校验过，只可能是更新版本加的币种；记成 REJECTED 这条处置就永远不执行了。
     */
    private static ExecResult gain(CurrencyService currency, ScenePlayer player, GmCurrencyGainPayload payload, boolean block) {
        int type = payload.getCurrencyType();
        if (Integer.compareUnsigned(type, Wallet.TYPE_COUNT) >= 0) {
            return new VersionSkew(PAYLOAD_INVALID);
        }
        int tip = block ? currency.block(player, type) : currency.unblock(player, type);
        return tip == 0 ? new Applied() : new Rejected(tip);
    }

    /**
     * 封锁 / 解封个人物品获取（同 mmorpg {@code GmSanctionInboxExecutor::BlockItemGain / UnblockItemGain}）：
     * {@code item_config_id == 0} → REJECTED(PayloadInvalid)；否则幂等写 {@code PlayerItemGainBlock}。
     */
    private static ExecResult itemGain(BagService bags, ScenePlayer player, GmItemGainPayload payload, boolean block) {
        int itemConfigId = payload.getItemConfigId();
        if (itemConfigId == 0) {
            return new Rejected(PAYLOAD_INVALID);
        }
        int tip = block ? bags.blockItemGain(player, itemConfigId) : bags.unblockItemGain(player, itemConfigId);
        return tip == 0 ? new Applied() : new Rejected(tip);
    }
}
