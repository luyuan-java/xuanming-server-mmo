package com.game.scene.asset;

import com.game.api.asset.AssetRpc;
import com.game.api.proto.AssetBundle;
import com.game.api.proto.AssetCurrency;
import com.game.api.proto.AssetItem;
import com.game.api.proto.AssetOpRequest;
import com.game.api.proto.AssetOpResponse;
import com.game.api.proto.AssetOutcome;
import com.game.api.proto.AssetStream;
import com.game.player.store.asset.AssetSeqState;
import com.game.player.store.asset.PersistedAssetLedger;
import com.game.player.store.state.PlayerState;
import com.game.scene.asset.AssetOpLedger.RecordKind;
import com.game.scene.audit.AssetAudit;
import com.game.scene.bag.BagService;
import com.game.scene.currency.CurrencyService;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.metrics.SceneMetrics.FrozenRejection;
import com.game.scene.player.Bag;
import com.game.scene.player.BagType;
import com.game.scene.player.Wallet;
import com.game.scene.world.SceneClock;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import com.game.table.AssetErrorTip;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 通用资产通道的 scene 侧（同 mmorpg {@code PlayerAssetOpSystem}）：别的服务（帮会 / 交易）给在线玩家扣货币、发货币与物品，
 * 每条请求带 (流, 纪元, seq)，这边在<b>场景逻辑线程</b>的同一次处理里做完「验签 → 找人 → 查账本 → 闸门 → 改资产 → 记账本 → 触发存盘」。
 * 账本与资产同在 {@code player_state} 一份记录里、同一次围栏写落盘，不存在「资产落了账本没落」的中间态。
 *
 * <p>契约（调用方必须知道的全部）：
 * <ul>
 *   <li>结局在 {@link AssetOpResponse#getOutcome()}：APPLIED（已应用，partial = 只发了一部分，转人工补偿）/ REJECTED（终局拒绝，已记账）/
 *       RETRY（暂时条件，未记账，同一 seq 稍后重投）/ NOT_HERE（玩家不在本节点，未记账）/ UNKNOWN（信封畸形、验签失败、纪元过期、跳号过远、
 *       seq 已滑出窗口；未记账，告警转人工，不得终结）；</li>
 *   <li>幂等：同一 (玩家, 流, 纪元, seq) 重复请求只读答复、绝不重办；</li>
 *   <li>不在调用里等落盘：记账后立刻请求存盘并如实回报 durable（结局出现在最近一次确认落库的存档里），调用方用同一 seq 重查直到
 *       durable = true 才终结；已见未 durable 的重查每 500 ms 至多再触发一次存盘。</li>
 * </ul>
 * 闸门在这一层判、判在记账之前，<b>不依赖</b> {@link CurrencyService} / {@link BagService} 里的闸（战斗结算、任务发奖等内部路径共用它们，
 * 基线 D48；那两层的冻结闸只是纵深防御）。冻结（跨节点换图的交出事务在途，{@link ScenePlayer#frozen()}）：未见 seq 一律 RETRY 27003、
 * 不记账（scene-handoff-spec §5.9；同基线「冻结或交接在途都回 RETRY」）——交出提交后玩家到了目标节点，调用方重投先得 NOT_HERE、
 * 按位置记录改投目标节点；没提交就原地解冻，重投照常应用。选目标中（RESOLVING）不冻结、照常应用；已见 seq 冻结中照常只读答复
 * （durable 看最近一次落库快照，冻结中不补存——交出就是这个玩家唯一的写，提交后由目标节点据实回报）。
 * 回合制战斗在途（备战或战斗中，{@link ScenePlayer#inBattle()}）：未见 seq 的扣 / 发回 RETRY 27002、不记账（第 7 步，scene-battle-spec §7.13，
 * 同基线）；判在冻结（第 5 步，两者都在时回 27003）与中止占位（第 6 步，战斗中照常记）之后。
 * 版本错位（第 8b 步）：请求里有本节点不认识的字段、币种、物品或宝宝种类 → RETRY 1006、不记账——表行只增不删，查不到只可能是更新的版本或
 * 还没热更过来的行；记成终局会让对侧白白退款或中止。判在全部确定性坏包校验之后，坏包在哪个版本上都照记 REJECTED。
 * 付款撤销扣回（TX_PAYMENT_REVERSAL）按配置号跨全部包拿回、绑定货币与绑定物品也扣，见 {@link BagService#preparePaymentReversal}。
 * 与基线的差异：退出存盘在途在 Java 版不存在（离场当场移除实例，
 * 之后的请求是 NOT_HERE）；Java 的批量入包整批原子，不会「写了一半」，所以物品段不会产生部分发放；货币净入账溢出在任何改动之前预检、
 * 记 REJECTED 27004（基线 uint64 无检查）。
 */
public final class AssetOpService {

    private static final Logger log = LoggerFactory.getLogger(AssetOpService.class);

    static final int CURRENCY_INSUFFICIENT = AssetErrorTip.asset_error.kAssetCurrencyInsufficient_VALUE;
    static final int BAG_FULL = AssetErrorTip.asset_error.kAssetBagFull_VALUE;
    static final int FROZEN = AssetErrorTip.asset_error.kAssetFrozen_VALUE;
    /** 回合制战斗在途（基线 kAssetInBattle，asset.cpp:750-796；RETRY 类，不记账）。 */
    static final int IN_BATTLE = AssetErrorTip.asset_error.kAssetInBattle_VALUE;
    static final int INVALID_BUNDLE = AssetErrorTip.asset_error.kAssetInvalidBundle_VALUE;
    static final int BLOCKED = AssetErrorTip.asset_error.kAssetBlocked_VALUE;
    static final int PLAYER_NOT_HERE = AssetErrorTip.asset_error.kAssetPlayerNotHere_VALUE;
    static final int PARTIAL_APPLIED = AssetErrorTip.asset_error.kAssetPartialApplied_VALUE;
    static final int AUTH_FAILED = AssetErrorTip.asset_error.kAssetAuthFailed_VALUE;

    /** 已见未 durable 的重查，两次触发存盘之间的最小间隔（基线 kAssetOpResaveMinIntervalMs）。 */
    static final long RESAVE_MIN_INTERVAL_MS = 500;
    /** 一个包的上限（扣出与发放相同，同基线）：货币 4 条、按数量的物品 16 条、完整实例 8 件。 */
    private static final int MAX_BUNDLE_CURRENCIES = 4;
    private static final int MAX_BUNDLE_ITEMS = 16;
    private static final int MAX_BUNDLE_INSTANCES = 8;
    /** 按数量的物品件数上限：扣出按每条算，发放按整包合计算（同基线；发放时每件不可叠加物要铸一个号）。 */
    private static final int MAX_BUNDLE_ITEM_COUNT = 4096;

    // 三个入口是 game-api 的 AssetRpc（wireName 同时是签名规范串第 3 行，调用方签名与这边验签共用那一个枚举）。

    private enum Direction { DEBIT, CREDIT }

    /** 流 ↔ 方向 ↔ 流水原因白名单（数值同基线 TransactionType）。「流 ↔ 调用方」由 {@link AssetOpAuth} 管。 */
    private record StreamRule(Direction direction, Map<Integer, AssetAudit.Reason> allowedTx) {
    }

    private static final Map<AssetStream, StreamRule> STREAM_RULES = Map.of(
            AssetStream.ASSET_STREAM_GUILD_DEBIT, new StreamRule(Direction.DEBIT,
                    Map.of(24, AssetAudit.Reason.GUILD_DONATE, 41, AssetAudit.Reason.GUILD_BOUNTY_ESCROW,
                            62, AssetAudit.Reason.GUILD_EMBLEM_UNLOCK)),
            AssetStream.ASSET_STREAM_GUILD_CREDIT, new StreamRule(Direction.CREDIT,
                    Map.of(25, AssetAudit.Reason.GUILD_SHOP, 26, AssetAudit.Reason.GUILD_ACTIVITY_REWARD,
                            42, AssetAudit.Reason.GUILD_WAR_REWARD, 43, AssetAudit.Reason.GUILD_BOUNTY_PAYOUT,
                            63, AssetAudit.Reason.GUILD_BOUNTY_REFUND, 64, AssetAudit.Reason.GUILD_EMBLEM_REFUND)),
            AssetStream.ASSET_STREAM_TRADE_DEBIT, new StreamRule(Direction.DEBIT,
                    Map.of(3, AssetAudit.Reason.AUCTION_SELL, 31, AssetAudit.Reason.PAYMENT_REVERSAL)),
            AssetStream.ASSET_STREAM_TRADE_CREDIT, new StreamRule(Direction.CREDIT,
                    Map.of(4, AssetAudit.Reason.AUCTION_BUY, 1, AssetAudit.Reason.TRADE,
                            30, AssetAudit.Reason.AUCTION_RETURN)),
            // 邮件独占；GM 与榜奖必须通过邮件附件，不允许借此直发。
            AssetStream.ASSET_STREAM_SYSTEM_CREDIT, new StreamRule(Direction.CREDIT,
                    Map.of(2, AssetAudit.Reason.MAIL_ATTACHMENT)));

    private final SceneWorld world;
    private final CurrencyService currency;
    private final BagService bags;
    private final AssetOpAuth auth;
    private final SceneClock clock;
    private final SceneMetrics metrics;
    private final java.util.function.LongSupplier petCapacity;
    private java.util.function.IntPredicate petKnown = tableId -> true;
    private java.util.function.IntPredicate petTransferable = tableId -> true;
    private java.util.function.Predicate<com.game.scene.player.PlayerPets> hasNormalPetSlot;
    private java.util.function.Consumer<ScenePlayer> onWornRemoved = player -> { };

    /** 不出指标（测试用）。 */
    public AssetOpService(SceneWorld world, CurrencyService currency, BagService bags, AssetOpAuth auth,
                          SceneClock clock) {
        this(world, currency, bags, auth, clock, SceneMetrics.noop());
    }

    public AssetOpService(SceneWorld world, CurrencyService currency, BagService bags, AssetOpAuth auth,
                          SceneClock clock, SceneMetrics metrics) {
        this(world, currency, bags, auth, clock, metrics, () -> 1);
    }

    public AssetOpService(SceneWorld world, CurrencyService currency, BagService bags, AssetOpAuth auth,
                          SceneClock clock, SceneMetrics metrics, java.util.function.LongSupplier petCapacity) {
        this.world = world;
        this.currency = currency;
        this.bags = bags;
        this.auth = auth;
        this.clock = clock;
        this.metrics = metrics;
        this.petCapacity = petCapacity;
        this.hasNormalPetSlot = pets -> pets.size() < petCapacity.getAsLong();
    }

    /** 绑定宝宝种类查表、转移守卫与普通携带位口径（禁止单宠转移绑定的专属神兽，且交易不占用专属赠送位）。 */
    public AssetOpService withPetRules(java.util.function.IntPredicate petKnown,
                                       java.util.function.IntPredicate petTransferable,
                                       java.util.function.Predicate<com.game.scene.player.PlayerPets> hasNormalPetSlot) {
        this.petKnown = java.util.Objects.requireNonNull(petKnown, "petKnown");
        this.petTransferable = java.util.Objects.requireNonNull(petTransferable, "petTransferable");
        this.hasNormalPetSlot = java.util.Objects.requireNonNull(hasNormalPetSlot, "hasNormalPetSlot");
        return this;
    }

    /** 扣回拿走了穿在身上的装备之后调用：重算属性、推面板（同基线 ApplyDebit 的 wornRemoved）。 */
    public AssetOpService withOnWornRemoved(java.util.function.Consumer<ScenePlayer> hook) {
        this.onWornRemoved = java.util.Objects.requireNonNull(hook, "hook");
        return this;
    }

    /** 进场景前（{@code PlayerInitializer}）：账本加载时判了损坏就大声报一次（该玩家的资产通道随之关闭，原数据不改写）。 */
    public static void checkLedgerOnLoad(ScenePlayer player) {
        String reason = player.assetLedger().invalidReason();
        if (reason != null) {
            log.error("[AssetOp] 账本损坏，关闭该玩家的资产通道（原样保留，等人工排查） player={} 原因={}",
                    Long.toUnsignedString(player.playerId()), reason);
        }
    }

    /** 处理一条请求（逻辑线程上调用）。每次结束打一行日志（日志可以带 player_id，指标不可以）。 */
    public AssetOpResponse handle(AssetRpc rpc, AssetOpRequest request) {
        AssetOpResponse response = decide(rpc, request);
        log.info("[AssetOp] rpc={} player={} stream={} epoch={} seq={} corr={} outcome={} reason={} durable={} partial={}",
                rpc.wireName(), Long.toUnsignedString(request.getPlayerId()), request.getStreamValue(),
                Long.toUnsignedString(request.getStreamEpoch()), Long.toUnsignedString(request.getSeq()),
                Long.toUnsignedString(request.getCorrelationId()), response.getOutcome(), response.getReason(),
                response.getDurable(), response.getPartial());
        return response;
    }

    // ------------------------------------------------------------------ 统一流程（顺序同基线 Decide）

    private AssetOpResponse decide(AssetRpc rpc, AssetOpRequest request) {
        boolean abort = rpc == AssetRpc.ABORT_DEBIT;
        boolean ack = rpc == AssetRpc.ACK_RECEIPT;
        // 1. 信封（不记账）
        if (request.getPlayerId() == 0 || request.getSeq() == 0 || request.getStreamEpoch() == 0) {
            log.warn("[AssetOp] 信封非法 rpc={} player={} seq={} epoch={}", rpc.wireName(),
                    Long.toUnsignedString(request.getPlayerId()), Long.toUnsignedString(request.getSeq()),
                    Long.toUnsignedString(request.getStreamEpoch()));
            return answer(AssetOutcome.ASSET_OUTCOME_UNKNOWN, INVALID_BUNDLE);
        }
        StreamRule rule = STREAM_RULES.get(request.getStream());
        if (rule == null) {
            log.warn("[AssetOp] 未知流 rpc={} stream={}", rpc.wireName(), request.getStreamValue());
            return answer(AssetOutcome.ASSET_OUTCOME_UNKNOWN, INVALID_BUNDLE);
        }
        // 中止收全部流（它只是给未见 seq 记一个拒绝占位），也不校验流水原因
        if (!abort && !ack) {
            Direction wanted = rpc == AssetRpc.DEBIT ? Direction.DEBIT : Direction.CREDIT;
            if (rule.direction() != wanted || !rule.allowedTx().containsKey(request.getTxType())) {
                log.warn("[AssetOp] 流方向或流水原因白名单不符 rpc={} stream={} tx_type={}", rpc.wireName(),
                        request.getStreamValue(), Integer.toUnsignedString(request.getTxType()));
                return answer(AssetOutcome.ASSET_OUTCOME_UNKNOWN, INVALID_BUNDLE);
            }
        }
        // 1b. 验签（不记账）：失败一律 fail-closed，不做开发放行
        long nowMs = clock.epochMillis();
        AssetOpAuth.Verdict verdict = auth.verify(rpc.wireName(), request, nowMs);
        if (verdict != AssetOpAuth.Verdict.OK) {
            log.warn("[AssetOp] 验签失败 rpc={} verdict={} caller={} stream={} seq={}", rpc.wireName(), verdict,
                    request.getAuth().getCaller(), request.getStreamValue(), Long.toUnsignedString(request.getSeq()));
            return answer(AssetOutcome.ASSET_OUTCOME_UNKNOWN, AUTH_FAILED);
        }
        if (ack && (!com.game.api.asset.AssetOpSignatures.CALLER_TRADE.equals(request.getAuth().getCaller())
                || request.getStream() != AssetStream.ASSET_STREAM_TRADE_DEBIT)) {
            return answer(AssetOutcome.ASSET_OUTCOME_UNKNOWN, AUTH_FAILED);
        }
        // 2. 找人（不记账）
        ScenePlayer player = world.playerById(request.getPlayerId());
        if (player == null) {
            return answer(AssetOutcome.ASSET_OUTCOME_NOT_HERE, PLAYER_NOT_HERE);
        }
        // 3. 账本损坏（加载时判的）：fail-closed
        AssetOpLedger ledger = player.assetLedger();
        if (ledger.invalidReason() != null) {
            log.error("[AssetOp] 账本损坏，拒绝一切资产操作 player={} rpc={} seq={}",
                    Long.toUnsignedString(request.getPlayerId()), rpc.wireName(), Long.toUnsignedString(request.getSeq()));
            return answer(AssetOutcome.ASSET_OUTCOME_RETRY, BLOCKED);
        }
        // 4. 分类
        int stream = request.getStreamValue();
        AssetSeqState state = ledger.classify(stream, request.getStreamEpoch(), request.getSeq());
        if (ack) return ackReceipt(player, request, state, nowMs);
        switch (state) {
            case INVALID -> {
                return answer(AssetOutcome.ASSET_OUTCOME_UNKNOWN, INVALID_BUNDLE);
            }
            case STALE_EPOCH, BEHIND_WINDOW, JUMP_TOO_FAR -> {
                // 调用方的守卫失效、库被重置 / 恢复，或存档回退过：不记账、不猜结局，原因留 0，调用方告警转人工
                log.error("[AssetOp] seq 不可采信 state={} player={} rpc={} stream={} req_epoch={} ledger_epoch={} seq={}"
                                + " watermark={} max_seq={}", state, Long.toUnsignedString(request.getPlayerId()),
                        rpc.wireName(), stream, Long.toUnsignedString(request.getStreamEpoch()),
                        Long.toUnsignedString(ledger.epochOf(stream)), Long.toUnsignedString(request.getSeq()),
                        Long.toUnsignedString(ledger.watermarkOf(stream)), Long.toUnsignedString(ledger.maxSeqOf(stream)));
                return answer(AssetOutcome.ASSET_OUTCOME_UNKNOWN, 0);
            }
            case APPLIED, REJECTED -> {
                return answerSeen(player, request, state == AssetSeqState.APPLIED, nowMs);
            }
            case UNSEEN, AHEAD_OF_WINDOW -> {
                // 继续走闸门
            }
        }
        // 5. 改动闸门（未见 seq 才走到这里，判在记账之前）。退出存盘在途在 Java 版就是 NOT_HERE。
        if (!fenced(player)) {
            // 存盘没有归属围栏：记下的结局可能被旧节点晚到的写回抹掉。中止占位也是一笔账本改动，同样要挡
            log.warn("[AssetOp] blocked: owner_epoch unknown rpc={} player={} stream={} seq={}", rpc.wireName(),
                    Long.toUnsignedString(request.getPlayerId()), stream, Long.toUnsignedString(request.getSeq()));
            return answer(AssetOutcome.ASSET_OUTCOME_RETRY, FROZEN);
        }
        if (player.frozen()) {
            // 交出事务在途：冻结快照已在写库，此刻的改动（含中止占位）会随实例移除而丢。不记账，调用方稍后重投
            // （提交了就到目标节点办，没提交就原地解冻后照常办）。选目标中（RESOLVING）不冻结，不在这里挡
            metrics.frozenRejection(FrozenRejection.ASSET_OP);
            log.info("[AssetOp] blocked: player frozen (cross-node transfer in flight) rpc={} player={} stream={} seq={}",
                    rpc.wireName(), Long.toUnsignedString(request.getPlayerId()), stream,
                    Long.toUnsignedString(request.getSeq()));
            return answer(AssetOutcome.ASSET_OUTCOME_RETRY, FROZEN);
        }
        // 6. 中止占位：给未见 seq 记一个 REJECTED（原因 0），此后这条 seq 永远拒绝
        if (abort) {
            return rejectAndRecord(player, request, 0, nowMs);
        }
        // 7. 应用闸门：回合制战斗在途（备战或战斗中）→ RETRY 27002，不记账（scene-battle-spec §7.13）；冻结 27003（第 5 步）优先、中止占位（第 6 步）照常
        if (player.inBattle()) {
            metrics.battleGateReject(SceneMetrics.BattleGate.ASSET);
            log.info("[AssetOp] blocked: player in turn battle rpc={} player={} stream={} seq={}", rpc.wireName(),
                    Long.toUnsignedString(request.getPlayerId()), stream, Long.toUnsignedString(request.getSeq()));
            return answer(AssetOutcome.ASSET_OUTCOME_RETRY, IN_BATTLE);
        }
        // 8. 包内容（确定性失败 → 记 REJECTED，免得调用方无限重投同一个坏包）
        AssetAudit.Reason reason = rule.allowedTx().get(request.getTxType());
        boolean reversal = reason == AssetAudit.Reason.PAYMENT_REVERSAL;
        String why = rpc == AssetRpc.DEBIT ? validateDebit(request.getBundle(), reversal) : validateCredit(request.getBundle());
        boolean trade = request.getStream() == AssetStream.ASSET_STREAM_TRADE_DEBIT
                || request.getStream() == AssetStream.ASSET_STREAM_TRADE_CREDIT;
        if (!trade && hasInstanceFields(request.getBundle())) {
            why = "caller may not transfer instances";
        }
        if (why == null && request.getStream() == AssetStream.ASSET_STREAM_GUILD_DEBIT
                && (request.getBundle().getCurrenciesCount() != 1 || request.getBundle().getItemsCount() != 0)) {
            why = "guild debit takes exactly one currency";
        }
        // 帮会流上两种不判获取封禁的退款，退的都是当初经 GUILD_DEBIT 扣走的那一种货币，不许夹带别的
        if (why == null && (reason == AssetAudit.Reason.GUILD_BOUNTY_REFUND || reason == AssetAudit.Reason.GUILD_EMBLEM_REFUND)
                && (request.getBundle().getCurrenciesCount() != 1 || request.getBundle().getItemsCount() != 0)) {
            why = "帮会退款只许恰好一条货币";
        }
        // 双银两与绑钻物理隔离：扣不出来就进不了流转。发放方向不拦——官方商品可以发绑定灵石，流水上与玩家成交分不开；
        // 付款撤销扣回不是流转，当初发的是绑定的也要拿回来
        if (why == null && rpc == AssetRpc.DEBIT && !reversal) {
            for (AssetCurrency c : request.getBundle().getCurrenciesList()) {
                if (c.getCurrencyType() == Wallet.BOUND_DIAMOND || c.getCurrencyType() == Wallet.BOUND_GOLD) {
                    why = "bound currency may not leave the player";
                    break;
                }
            }
        }
        if (why != null) {
            log.warn("[AssetOp] 包内容非法 rpc={} player={} seq={} why={}", rpc.wireName(),
                    Long.toUnsignedString(request.getPlayerId()), Long.toUnsignedString(request.getSeq()), why);
            return rejectAndRecord(player, request, INVALID_BUNDLE, nowMs);
        }
        // 8b. 版本错位：不记账、不改资产、不存盘，等玩家落到认识它的节点再办；应用段从此可以假定每个配置号都查得到行
        String skew = versionSkew(request);
        if (skew != null) {
            log.warn("[AssetOp] metric=persist_version_skew where=asset_request rpc={} player={} stream={} seq={} cause={}; answering RETRY",
                    rpc.wireName(), Long.toUnsignedString(request.getPlayerId()), stream,
                    Long.toUnsignedString(request.getSeq()), skew);
            return answer(AssetOutcome.ASSET_OUTCOME_RETRY, BagService.VERSION_SKEW);
        }
        return rpc == AssetRpc.DEBIT ? applyDebit(player, request, reason, nowMs)
                : applyCredit(player, request, reason, nowMs);
    }

    /** 本实例的存盘受 owner_epoch 围栏保护（epoch 0 = 没有围栏，fail-closed）。 */
    private static boolean fenced(ScenePlayer player) {
        return player.ownerEpoch() != 0;
    }

    // ------------------------------------------------------------------ 包内容校验

    /** 货币条目：数额 ∈ [1, Long.MAX_VALUE]（uint64 放在 long 里，超过即为负）、类型不重复。类型认不认识是第 8b 步的事。null = 合法。 */
    private static String validateCurrencies(AssetBundle bundle) {
        Set<Integer> types = new HashSet<>();
        for (AssetCurrency c : bundle.getCurrenciesList()) {
            if (c.getAmount() < 1) {
                return "currency amount out of range";
            }
            if (!types.add(c.getCurrencyType())) {
                return "duplicate currency type";
            }
        }
        return null;
    }

    /** 请求里本节点解释不了的东西（第 8b 步）；null = 都认识。 */
    private String versionSkew(AssetOpRequest request) {
        if (com.game.scene.player.NewerVersionFields.carriedBy(request)) {
            return "request carries fields unknown to this version";
        }
        AssetBundle bundle = request.getBundle();
        for (AssetCurrency c : bundle.getCurrenciesList()) {
            if (Integer.compareUnsigned(c.getCurrencyType(), Wallet.TYPE_COUNT) >= 0) {
                return "currency_type=" + Integer.toUnsignedString(c.getCurrencyType()) + " unknown to this version";
            }
        }
        for (AssetItem item : bundle.getItemsList()) {
            if (bags.tables().item(item.getConfigId()) == null) {
                return "Item config_id=" + Integer.toUnsignedString(item.getConfigId()) + " not on this node";
            }
        }
        for (var instance : bundle.getItemInstancesList()) {
            if (bags.tables().item(instance.getConfigId()) == null) {
                return "Item config_id=" + Integer.toUnsignedString(instance.getConfigId()) + " not on this node";
            }
        }
        if (bundle.hasPetInstance() && !petKnown.test(bundle.getPetInstance().getPetTableId())) {
            return "Pet pet_table_id=" + Integer.toUnsignedString(bundle.getPetInstance().getPetTableId()) + " not on this node";
        }
        return null;
    }

    private static boolean hasInstanceFields(AssetBundle bundle) {
        return bundle.getItemUuidsCount() > 0 || bundle.getPetId() != 0
                || bundle.getItemInstancesCount() > 0 || bundle.hasPetInstance();
    }

    /**
     * 扣出包：非空、不超上限、各项不重复、每条数量 1..{@link #MAX_BUNDLE_ITEM_COUNT}。按数量只收可叠加的非装备——强化、镶嵌、随机属性都在实例上，
     * 按数量扣出再按数量发给对侧会无声丢失，装备只按实例转移。表里查不到的配置号留给第 8b 步。返回 null = 合法。
     *
     * @param anyItemByConfig 付款撤销扣回：与官方发放同口径，按配置号与数量扣，不可叠加物与装备也收
     */
    private String validateDebit(AssetBundle bundle, boolean anyItemByConfig) {
        if (bundle.getItemInstancesCount() > 0 || bundle.hasPetInstance()) {
            return "debit carries credit-only instances";
        }
        if (bundle.getCurrenciesCount() > MAX_BUNDLE_CURRENCIES || bundle.getItemsCount() > MAX_BUNDLE_ITEMS
                || bundle.getItemUuidsCount() > MAX_BUNDLE_INSTANCES) {
            return "debit entry limit exceeded";
        }
        if (bundle.getCurrenciesCount() + bundle.getItemsCount() + bundle.getItemUuidsCount() == 0 && bundle.getPetId() == 0) {
            return "debit bundle is empty";
        }
        String currencyError = validateCurrencies(bundle);
        if (currencyError != null) {
            return currencyError;
        }
        Set<Integer> configs = new HashSet<>();
        for (AssetItem item : bundle.getItemsList()) {
            if (item.getConfigId() == 0 || item.getCount() == 0
                    || Integer.compareUnsigned(item.getCount(), MAX_BUNDLE_ITEM_COUNT) > 0 || !configs.add(item.getConfigId())) {
                return "quantity debit requires distinct non-zero configs with a count in [1, 4096]";
            }
            var spec = bags.tables().item(item.getConfigId());
            if (!anyItemByConfig && spec != null && (!spec.stackable() || spec.equipKind() != 0)) {
                return "quantity debit takes stackable non-equipment only";
            }
        }
        Set<Long> ids = new HashSet<>();
        for (long id : bundle.getItemUuidsList()) {
            if (id == 0 || !ids.add(id)) {
                return "debit instance id is 0 or duplicated";
            }
        }
        return null;
    }

    /** 发放包：非空、不超上限、各项不重复、每条数量 ≥ 1 且合计 ≤ {@link #MAX_BUNDLE_ITEM_COUNT}。表里查不到的配置号留给第 8b 步。返回 null = 合法。 */
    private String validateCredit(AssetBundle bundle) {
        String instanceError = validateInstances(bundle);
        if (instanceError != null) return instanceError;
        if (bundle.getCurrenciesCount() + bundle.getItemsCount() + bundle.getItemInstancesCount() < 1 && !bundle.hasPetInstance()) {
            return "credit 包为空";
        }
        if (bundle.getCurrenciesCount() > MAX_BUNDLE_CURRENCIES || bundle.getItemsCount() > MAX_BUNDLE_ITEMS) {
            return "credit entry limit exceeded";
        }
        String currencyError = validateCurrencies(bundle);
        if (currencyError != null) {
            return currencyError;
        }
        Set<Integer> configs = new HashSet<>();
        long total = 0;
        for (AssetItem item : bundle.getItemsList()) {
            total += Integer.toUnsignedLong(item.getCount());
            if (item.getCount() == 0 || total > MAX_BUNDLE_ITEM_COUNT) {
                return "credit item count is 0 or the total exceeds 4096";
            }
            if (item.getConfigId() == 0 || !configs.add(item.getConfigId())) {
                return "credit item config_id is 0 or duplicated";
            }
        }
        return null;
    }

    private String validateInstances(AssetBundle bundle) {
        // 扣出选择字段不属于入账命令；正式交易信用包只带完整原件。旧调用方若仍带选择字段，则逐项交叉校验。
        if (bundle.getItemInstancesCount() > MAX_BUNDLE_INSTANCES || bundle.getItemUuidsCount() != 0
                && bundle.getItemUuidsCount() != bundle.getItemInstancesCount()) return "完整实例与身份数量不符";
        var complete = com.game.api.proto.AssetSnapshot.newBuilder().addAllItems(bundle.getItemInstancesList());
        if (bundle.hasPetInstance()) complete.setPet(bundle.getPetInstance());
        if (complete.build().getSerializedSize() > 64 * 1024) return "完整实例快照超过64KiB";
        var ids = new java.util.HashSet<Long>();
        for (int i = 0; i < bundle.getItemInstancesCount(); i++) {
            var item = bundle.getItemInstances(i);
            // 表行在才判堆叠上限（实例只收不可叠加物）；查不到的留给第 8b 步
            var spec = bags.tables().item(item.getConfigId());
            if (item.getConfigId() == 0 || spec != null && spec.maxStackSize() != 1) return "instance config is 0 or stackable";
            if (item.getItemUuid() == 0 || bundle.getItemUuidsCount() != 0 && item.getItemUuid() != bundle.getItemUuids(i)
                    || !ids.add(item.getItemUuid())
                    || item.getStackSize() != 1 || item.getInstanceProto().isEmpty() || item.getInstanceProto().size() > 16 * 1024) return "完整物品实例非法";
            try {
                var raw = com.game.player.store.state.BagItemState.parseFrom(item.getInstanceProto());
                if (raw.getItemUuid() != item.getItemUuid() || raw.getConfigId() != item.getConfigId() || raw.getStackSize() != 1) return "完整物品与身份字段不符";
            } catch (com.google.protobuf.InvalidProtocolBufferException error) { return "完整物品字节损坏"; }
        }
        if (bundle.hasPetInstance()) {
            var pet = bundle.getPetInstance();
            if (pet.getPetId() == 0 || pet.getPetTableId() == 0 || bundle.getPetId() != 0 && pet.getPetId() != bundle.getPetId() || pet.getInstanceProto().isEmpty()
                    || pet.getInstanceProto().size() > 16 * 1024) return "完整宝宝实例非法";
            try {
                var raw = com.game.player.store.state.PetEntry.parseFrom(pet.getInstanceProto());
                if (raw.getPetId() != pet.getPetId() || raw.getPetTableId() != pet.getPetTableId()
                        || !raw.getName().equals(pet.getName()) || raw.getLevel() != pet.getLevel()) return "完整宝宝与身份字段不符";
            } catch (com.google.protobuf.InvalidProtocolBufferException error) { return "完整宝宝字节损坏"; }
        } else if (bundle.getPetId() != 0) return "缺少完整宝宝快照";
        return null;
    }

    // ------------------------------------------------------------------ 应用

    private AssetOpResponse applyDebit(ScenePlayer player, AssetOpRequest request, AssetAudit.Reason reason,
                                       long nowMs) {
        if (request.getStream() == AssetStream.ASSET_STREAM_TRADE_DEBIT) return applyTradeDebit(player, request, reason, nowMs);
        AssetCurrency c = request.getBundle().getCurrencies(0);
        int type = c.getCurrencyType();
        long amount = c.getAmount();
        if (player.wallet().balance(type) < amount) {
            return rejectAndRecord(player, request, CURRENCY_INSUFFICIENT, nowMs);
        }
        Wallet.Change change = currency.deduct(player, type, amount, reason, request.getCorrelationId());
        if (!change.ok()) {
            // 闸门与余额都过了，不该失败。不记账、回 RETRY：记成 REJECTED 会把没看懂的失败变成终局
            log.error("[AssetOp] 扣款在闸门之后仍失败 player={} seq={} currency_type={} amount={} tip={}",
                    Long.toUnsignedString(request.getPlayerId()), Long.toUnsignedString(request.getSeq()), type, amount,
                    change.tipId());
            return answer(AssetOutcome.ASSET_OUTCOME_RETRY, change.tipId());
        }
        if (!record(player, request, RecordKind.APPLIED, 0)) {
            // 钱已扣却记不上账：重投会再扣一次。只能大声报错，按流水关联号人工对账补偿（正常路径不可达）
            log.error("[AssetOp] 扣款已生效但记账前置被破坏 player={} stream={} epoch={} seq={} corr={}",
                    Long.toUnsignedString(request.getPlayerId()), request.getStreamValue(),
                    Long.toUnsignedString(request.getStreamEpoch()), Long.toUnsignedString(request.getSeq()),
                    Long.toUnsignedString(request.getCorrelationId()));
            return answer(AssetOutcome.ASSET_OUTCOME_UNKNOWN, 0);
        }
        return applied(player, request, false, nowMs);
    }

    private AssetOpResponse applyTradeDebit(ScenePlayer player, AssetOpRequest request, AssetAudit.Reason reason, long nowMs) {
        if (request.getCorrelationId() == 0) return rejectAndRecord(player, request, INVALID_BUNDLE, nowMs);
        var bundle = request.getBundle();
        for (var c : bundle.getCurrenciesList()) {
            if (player.wallet().balance(c.getCurrencyType()) < c.getAmount()) return rejectAndRecord(player, request, CURRENCY_INSUFFICIENT, nowMs);
        }
        var counts = new java.util.TreeMap<Integer, Long>(Integer::compareUnsigned);
        for (var item : bundle.getItemsList()) counts.put(item.getConfigId(), Integer.toUnsignedLong(item.getCount()));
        boolean acrossBags = reason == AssetAudit.Reason.PAYMENT_REVERSAL && !counts.isEmpty() && bundle.getItemUuidsCount() == 0;
        var prepared = acrossBags ? bags.preparePaymentReversal(player, counts)
                : bags.prepareDebit(player, counts, bundle.getItemUuidsList());
        // 押在战斗里、带新版本字段都是会自己消失的条件：等宝宝那一段确定性校验也跑完再回 RETRY，同包里的坏条目照记终局（同基线 ApplyDebit）
        boolean itemsMustWait = prepared.tip() == BagService.HELD_FOR_BATTLE || prepared.tip() == BagService.VERSION_SKEW;
        if (prepared.tip() != 0 && !itemsMustWait) return rejectAndRecord(player, request, prepared.tip(), nowMs);
        var snapshot = com.game.api.proto.AssetSnapshot.newBuilder();
        for (var item : prepared.instances()) {
            if (item.getSerializedSize() > 16 * 1024) return rejectAndRecord(player, request, INVALID_BUNDLE, nowMs);
            snapshot.addItems(com.game.api.proto.AssetItemInstance.newBuilder().setItemUuid(item.getItemUuid())
                    .setConfigId(item.getConfigId()).setStackSize(item.getStackSize()).setInstanceProto(item.toByteString()));
        }
        var pets = com.game.scene.player.PlayerPets.restore(player.pets().toState());
        if (bundle.getPetId() != 0) {
            var pet = player.pets().toState().getPetsList().stream().filter(entry -> entry.getPetId() == bundle.getPetId()).findFirst().orElse(null);
            if (pet == null || player.pets().activePetId() == bundle.getPetId() || pet.getSerializedSize() > 16 * 1024) {
                return rejectAndRecord(player, request, INVALID_BUNDLE, nowMs);
            }
            if (!petTransferable.test(pet.getPetTableId())) {
                return rejectAndRecord(player, request, com.game.table.PetErrorTip.pet_error.kPetNotTransferable_VALUE, nowMs);
            }
            snapshot.setPet(com.game.api.proto.AssetPetInstance.newBuilder().setPetId(pet.getPetId()).setPetTableId(pet.getPetTableId())
                    .setName(pet.getName()).setLevel(pet.getLevel()).setInstanceProto(pet.toByteString()));
            pets.takeTransferred(pet.getPetId());
        }
        if (itemsMustWait) return answer(AssetOutcome.ASSET_OUTCOME_RETRY, prepared.tip());
        if (bundle.getCurrenciesCount() == 1) snapshot.setCurrency(bundle.getCurrencies(0));
        var receipt = com.game.player.store.state.AssetOpReceiptState.newBuilder().setSeq(request.getSeq())
                .setRequestDigest(com.game.api.asset.AssetOpSignatures.requestDigest(request)).setSnapshotProto(snapshot.build().toByteString())
                .setCorrelationId(request.getCorrelationId()).build();
        if (!player.assetLedger().canKeepReceipt(request.getStreamValue(), request.getStreamEpoch(), receipt)) {
            return answer(AssetOutcome.ASSET_OUTCOME_RETRY, BAG_FULL);
        }
        for (var c : bundle.getCurrenciesList()) {
            var change = currency.deduct(player, c.getCurrencyType(), c.getAmount(), reason, request.getCorrelationId());
            // 冻结、余额都在同一线程上刚判过，类型互不相同：扣不动只能是不变量坏了
            if (!change.ok()) throw new IllegalStateException("prechecked trade debit failed tip=" + change.tipId());
        }
        player.pets().commitPrepared(pets);
        prepared.commit(reason, request.getCorrelationId());
        if (prepared.removesWorn()) onWornRemoved.accept(player);
        if (!record(player, request, RecordKind.APPLIED, 0)) throw new IllegalStateException("托管效果已应用但记账失败");
        player.assetLedger().keepReceipt(request.getStreamValue(), request.getStreamEpoch(), receipt);
        return applied(player, request, false, nowMs).toBuilder().setSnapshot(snapshot).build();
    }

    /**
     * 发放（同基线 ApplyCredit 的顺序）：货币预检（封禁 → 终局拒绝；净入账溢出 → 终局拒绝 27004，基线没有这一条）→ 物品（整批原子）→ 货币 → 结局。
     * 先物品后货币：只有物品会暂时失败（背包满），先做它就不会留下半截。已有改动后又失败记部分发放（APPLIED + partial）。
     */
    private AssetOpResponse applyCredit(ScenePlayer player, AssetOpRequest request, AssetAudit.Reason reason,
                                        long nowMs) {
        // 欠款到期按同一时刻判，预检的结论才对后面的加币成立
        long nowSeconds = nowMs / 1000;
        AssetBundle bundle = request.getBundle();
        java.util.List<com.game.player.store.state.BagItemState> transferredItems = new java.util.ArrayList<>();
        var transferredPets = com.game.scene.player.PlayerPets.restore(player.pets().toState());
        if (hasInstanceFields(bundle)) {
            try {
                for (var instance : bundle.getItemInstancesList()) transferredItems.add(com.game.player.store.state.BagItemState.parseFrom(instance.getInstanceProto()));
                if (bundle.hasPetInstance()) {
                    var incomingPet = com.game.player.store.state.PetEntry.parseFrom(bundle.getPetInstance().getInstanceProto());
                    if (!petTransferable.test(incomingPet.getPetTableId())) {
                        return rejectAndRecord(player, request, com.game.table.PetErrorTip.pet_error.kPetNotTransferable_VALUE, nowMs);
                    }
                    if (!hasNormalPetSlot.test(transferredPets) || transferredPets.find(bundle.getPetInstance().getPetId()) != null) {
                        return answer(AssetOutcome.ASSET_OUTCOME_RETRY, com.game.table.PetErrorTip.pet_error.kPetSlotFull_VALUE);
                    }
                    transferredPets.putTransferred(incomingPet);
                }
            } catch (com.google.protobuf.InvalidProtocolBufferException | IllegalArgumentException error) {
                return rejectAndRecord(player, request, INVALID_BUNDLE, nowMs);
            }
        }
        // (a) 货币预检：封禁与溢出都必须在任何改动之前判掉（退回本人的资产不判获取封禁，见 Reason.countsAsGain）
        for (AssetCurrency c : bundle.getCurrenciesList()) {
            int tip = currency.checkAdd(player, c.getCurrencyType(), c.getAmount(), reason, nowSeconds);
            if (tip == Wallet.FROZEN) {
                // 第 5 步已挡掉冻结，同一线程上到不了这里；万一到了也只能是暂时条件，不记账
                return answer(AssetOutcome.ASSET_OUTCOME_RETRY, FROZEN);
            }
            if (tip == Wallet.BLOCKED) {
                return rejectAndRecord(player, request, BLOCKED, nowMs);
            }
            if (tip != 0) {
                log.warn("[AssetOp] 发放会让余额溢出，按坏包拒绝 player={} seq={} currency_type={} amount={}",
                        Long.toUnsignedString(request.getPlayerId()), Long.toUnsignedString(request.getSeq()),
                        c.getCurrencyType(), Long.toUnsignedString(c.getAmount()));
                return rejectAndRecord(player, request, INVALID_BUNDLE, nowMs);
            }
        }
        boolean anyMutated = false;
        // (b) 物品：Java 的批量入包先规划后写入，要么全写要么一点不动
        if (bundle.getItemsCount() > 0 || hasInstanceFields(bundle)) {
            Map<Integer, Long> counts = new LinkedHashMap<>();
            for (AssetItem item : bundle.getItemsList()) {
                counts.put(item.getConfigId(), Integer.toUnsignedLong(item.getCount()));
            }
            if (hasInstanceFields(bundle)) {
                var prepared = bags.prepareCredit(player, counts, transferredItems, reason);
                if (prepared.tip() != 0) return itemsFailed(player, request, prepared.tip(), nowMs);
                player.pets().commitPrepared(transferredPets);
                prepared.commit(reason, request.getCorrelationId());
            } else {
                Bag.AddResult result = bags.addItems(player, BagType.INVENTORY, counts, reason, request.getCorrelationId(), "");
                if (!result.ok()) return itemsFailed(player, request, result.tip(), nowMs);
            }
            anyMutated = true;
        }
        // (c) 货币（补缴抵扣属于正常应用）。(a) 的预检在同一线程上、按同一时刻刚做过，这里不会失败；失败分支只作防御（结构同基线）
        String failedWhat = null;
        int failedTip = 0;
        for (AssetCurrency c : bundle.getCurrenciesList()) {
            Wallet.Change change = currency.add(player, c.getCurrencyType(), c.getAmount(), reason,
                    request.getCorrelationId(), nowSeconds);
            if (change.ok()) {
                anyMutated = true;
                continue;
            }
            if (!anyMutated) {
                // 一点没改：安全重投，不记账
                return answer(AssetOutcome.ASSET_OUTCOME_RETRY, change.tipId());
            }
            failedTip = change.tipId();
            failedWhat = "currency_type=" + Integer.toUnsignedString(c.getCurrencyType());
            break;
        }
        // (d) 结局
        boolean partial = failedWhat != null;
        if (!record(player, request, partial ? RecordKind.APPLIED_PARTIAL : RecordKind.APPLIED, 0)) {
            log.error("[AssetOp] 发放已生效但记账前置被破坏 player={} stream={} epoch={} seq={} corr={}",
                    Long.toUnsignedString(request.getPlayerId()), request.getStreamValue(),
                    Long.toUnsignedString(request.getStreamEpoch()), Long.toUnsignedString(request.getSeq()),
                    Long.toUnsignedString(request.getCorrelationId()));
            return answer(AssetOutcome.ASSET_OUTCOME_UNKNOWN, 0);
        }
        if (partial) {
            // 人工补偿的唯一依据：哪笔操作、卡在哪一条、什么错
            log.error("[AssetOp] partial player={} stream={} epoch={} seq={} corr={} failed={} tip={}",
                    Long.toUnsignedString(request.getPlayerId()), request.getStreamValue(),
                    Long.toUnsignedString(request.getStreamEpoch()), Long.toUnsignedString(request.getSeq()),
                    Long.toUnsignedString(request.getCorrelationId()), failedWhat, failedTip);
        }
        return applied(player, request, partial, nowMs);
    }

    /** 物品段零改动失败：按错误类别选结局（封禁终局拒绝排在可重试的满包/铸号预检之前，PARITY 2026-11-06）。 */
    private AssetOpResponse itemsFailed(ScenePlayer player, AssetOpRequest request, int tip, long nowMs) {
        if (tip == BagService.ITEM_BLOCKED) {
            return rejectAndRecord(player, request, BLOCKED, nowMs);
        }
        if (tip == Bag.NO_SPACE) {
            // 空间不足：暂时条件，同一 seq 稍后重投（超过业务时限由调用方改发中止）
            return answer(AssetOutcome.ASSET_OUTCOME_RETRY, BAG_FULL);
        }
        if (tip == BagService.REFUSED) {
            if (player.frozen()) {
                return answer(AssetOutcome.ASSET_OUTCOME_RETRY, FROZEN);
            }
            return rejectAndRecord(player, request, BLOCKED, nowMs);
        }
        if (tip == Bag.INVALID_PARAM) {
            // 数量已校验过，剩下的只有物品 guid 发不出号（节点号租约丢失等）：暂时条件，不记账（同基线的号段余量预检回 RETRY 0）
            log.warn("[AssetOp] 物品 guid 发不出号，暂不发放 player={} seq={}", Long.toUnsignedString(request.getPlayerId()),
                    Long.toUnsignedString(request.getSeq()));
            return answer(AssetOutcome.ASSET_OUTCOME_RETRY, 0);
        }
        return answer(AssetOutcome.ASSET_OUTCOME_RETRY, tip);
    }

    // ------------------------------------------------------------------ 记账、答复、durable

    /**
     * 记一次结局。先复核前置再写（{@link AssetOpLedger#record} 自己保证前置失败什么都不改、不会留下纪元 0 的空流）。
     */
    private static boolean record(ScenePlayer player, AssetOpRequest request, RecordKind kind, int reasonTipId) {
        var ledger = player.assetLedger();
        if (!ledger.record(request.getStreamValue(), request.getStreamEpoch(), request.getSeq(), kind, reasonTipId)) return false;
        ledger.keepReceipt(request.getStreamValue(), request.getStreamEpoch(),
                com.game.player.store.state.AssetOpReceiptState.newBuilder().setSeq(request.getSeq())
                        .setRequestDigest(com.game.api.asset.AssetOpSignatures.requestDigest(request))
                        .setCorrelationId(request.getCorrelationId()).build());
        return true;
    }

    /** 记一次拒绝并答复（原因 0 = 中止占位）。 */
    private AssetOpResponse rejectAndRecord(ScenePlayer player, AssetOpRequest request, int reasonTipId, long nowMs) {
        if (!record(player, request, RecordKind.REJECTED, reasonTipId)) {
            log.error("[AssetOp] 记账前置被破坏（拒绝） player={} stream={} epoch={} seq={}",
                    Long.toUnsignedString(request.getPlayerId()), request.getStreamValue(),
                    Long.toUnsignedString(request.getStreamEpoch()), Long.toUnsignedString(request.getSeq()));
            return answer(AssetOutcome.ASSET_OUTCOME_UNKNOWN, 0);
        }
        return AssetOpResponse.newBuilder()
                .setOutcome(AssetOutcome.ASSET_OUTCOME_REJECTED)
                .setReason(reasonTipId)
                .setDurable(persistAndProbe(player, request, false, nowMs))
                .build();
    }

    private AssetOpResponse applied(ScenePlayer player, AssetOpRequest request, boolean partial, long nowMs) {
        return AssetOpResponse.newBuilder()
                .setOutcome(AssetOutcome.ASSET_OUTCOME_APPLIED)
                .setReason(partial ? PARTIAL_APPLIED : 0)
                .setPartial(partial)
                .setDurable(persistAndProbe(player, request, true, nowMs))
                .build();
    }

    /** 已见 seq 的只读答复：回原结局，允许时补一次存盘把 durable 追平。不经过任何闸门（结局早已固定）。 */
    private AssetOpResponse answerSeen(ScenePlayer player, AssetOpRequest request, boolean applied, long nowMs) {
        AssetOpLedger ledger = player.assetLedger();
        int stream = request.getStreamValue();
        AssetOpResponse.Builder response = AssetOpResponse.newBuilder();
        var receipt = ledger.receipt(stream, request.getStreamEpoch(), request.getSeq());
        if (receipt == null || receipt.getCorrelationId() != request.getCorrelationId()
                || !receipt.getRequestDigest().equals(com.game.api.asset.AssetOpSignatures.requestDigest(request))) {
            // 老存档只保留位图时仍阻止重复应用，但不能证明本次载荷就是原请求。
            return answer(AssetOutcome.ASSET_OUTCOME_UNKNOWN, INVALID_BUNDLE);
        }
        if (!receipt.getSnapshotProto().isEmpty()) {
            try { response.setSnapshot(com.game.api.proto.AssetSnapshot.parseFrom(receipt.getSnapshotProto())); }
            catch (com.google.protobuf.InvalidProtocolBufferException error) { return answer(AssetOutcome.ASSET_OUTCOME_UNKNOWN, INVALID_BUNDLE); }
        }
        if (applied) {
            response.setOutcome(AssetOutcome.ASSET_OUTCOME_APPLIED);
            if (ledger.isPartial(stream, request.getSeq())) {
                response.setPartial(true).setReason(PARTIAL_APPLIED);
            }
        } else {
            // 原因环被挤掉时回 0；中止占位本来就是 0
            response.setOutcome(AssetOutcome.ASSET_OUTCOME_REJECTED)
                    .setReason(ledger.rejectionReason(stream, request.getSeq()));
        }
        boolean durable = durable(player, request, applied);
        // 冻结中不补存（交出就是这个玩家唯一的写，冻结快照里已有这条结局；提交后由目标节点据实回报 durable）
        if (!durable && fenced(player) && !player.frozen()) {
            // 限频：调用方按 100 / 200 / 400 ms 重查，不限频会把序列化 + 比对打成热路径
            if (!ledger.persistRequestedWithin(nowMs, RESAVE_MIN_INTERVAL_MS)) {
                durable = persistAndProbe(player, request, applied, nowMs);
            }
        }
        return response.setDurable(durable).build();
    }

    private AssetOpResponse ackReceipt(ScenePlayer player, AssetOpRequest request, AssetSeqState state, long nowMs) {
        if (state != AssetSeqState.APPLIED || !fenced(player) || player.frozen()) {
            return answer(AssetOutcome.ASSET_OUTCOME_RETRY, FROZEN);
        }
        var receipt = player.assetLedger().receipt(request.getStreamValue(), request.getStreamEpoch(), request.getSeq());
        if (receipt == null || receipt.getCorrelationId() != request.getCorrelationId()
                || !receipt.getRequestDigest().equals(com.game.api.asset.AssetOpSignatures.requestDigest(request))) {
            return answer(AssetOutcome.ASSET_OUTCOME_UNKNOWN, INVALID_BUNDLE);
        }
        player.assetLedger().ackReceipt(request.getStreamValue(), request.getStreamEpoch(), request.getSeq(), request.getCorrelationId());
        world.requestSave(player);
        boolean durable = durable(player, request, true);
        if (durable) {
            var stored = player.persistedState().getAssetLedger().getStreamsList().stream()
                    .filter(stream -> stream.getStream() == request.getStreamValue()).findFirst().orElseThrow();
            durable = stored.getReceiptsList().stream().anyMatch(saved -> saved.getSeq() == request.getSeq()
                    && saved.getSnapshotProto().isEmpty() && saved.getCorrelationId() == request.getCorrelationId()
                    && saved.getRequestDigest().equals(receipt.getRequestDigest()));
        }
        return AssetOpResponse.newBuilder().setOutcome(AssetOutcome.ASSET_OUTCOME_APPLIED).setDurable(durable).build();
    }

    /** 记账之后统一走这里：立刻请求存盘，如实回报 durable，不在调用里等落盘。 */
    private boolean persistAndProbe(ScenePlayer player, AssetOpRequest request, boolean expectApplied, long nowMs) {
        player.assetLedger().markPersistRequested(nowMs);
        SceneWorld.SaveRequest save = world.requestSave(player);
        boolean durable = durable(player, request, expectApplied);
        if (save == SceneWorld.SaveRequest.UNCHANGED && !durable) {
            // 没写 = 内存与最近一次落库快照相同；结局既然已在内存里就必然也在快照里。走到这里说明比对或快照维护有 bug
            log.error("[AssetOp] 存盘因与落库快照相同被跳过，但结局不在快照里 player={} stream={} epoch={} seq={}",
                    Long.toUnsignedString(request.getPlayerId()), request.getStreamValue(),
                    Long.toUnsignedString(request.getStreamEpoch()), Long.toUnsignedString(request.getSeq()));
        }
        return durable;
    }

    /**
     * 结局已出现在最近一次确认落库的存档里（只看落库快照，不另建水位）。快照用只读视图 {@link PersistedAssetLedger} 判——与帮会离线读
     * 已落盘账本（guild-economy-spec §4.9）是同一份判定代码，「scene 说 durable」与「调用方离线读到结论」不会分叉。
     */
    private static boolean durable(ScenePlayer player, AssetOpRequest request, boolean expectApplied) {
        PlayerState persisted = player.persistedState();
        if (persisted == null || !persisted.hasAssetLedger()) {
            return false;
        }
        PersistedAssetLedger onDisk = PersistedAssetLedger.restore(persisted.getAssetLedger());
        int stream = request.getStreamValue();
        if (onDisk.invalidReason() != null || onDisk.epochOf(stream) != request.getStreamEpoch()) {
            return false;
        }
        if (!onDisk.identityMatches(stream, request.getStreamEpoch(), request.getSeq(), request.getCorrelationId(),
                com.game.api.asset.AssetOpSignatures.requestDigest(request))) return false;
        AssetSeqState state = onDisk.classify(stream, request.getStreamEpoch(), request.getSeq());
        if (state != AssetSeqState.APPLIED && state != AssetSeqState.REJECTED) {
            return false;
        }
        if ((state == AssetSeqState.APPLIED) != expectApplied) {
            // 盘上结局与内存结局不同：结局固定被破坏，只可能是 bug。不敢报 durable，让调用方继续重查并告警
            log.error("[AssetOp] 落库快照结局与内存结局不一致 player={} stream={} epoch={} seq={} on_disk={} expect_applied={}",
                    Long.toUnsignedString(request.getPlayerId()), stream, Long.toUnsignedString(request.getStreamEpoch()),
                    Long.toUnsignedString(request.getSeq()), state, expectApplied);
            return false;
        }
        var receipt = player.assetLedger().receipt(stream, request.getStreamEpoch(), request.getSeq());
        if (receipt != null) {
            var stored = persisted.getAssetLedger().getStreamsList().stream().filter(entry -> entry.getStream() == stream).findFirst().orElse(null);
            if (stored == null || stored.getReceiptsList().stream().noneMatch(receipt::equals)) return false;
        }
        return true;
    }

    private static AssetOpResponse answer(AssetOutcome outcome, int reason) {
        return AssetOpResponse.newBuilder().setOutcome(outcome).setReason(reason).build();
    }

    /** 测试用：流 → 允许的流水原因（只读）。 */
    static Map<Integer, AssetAudit.Reason> allowedTx(AssetStream stream) {
        StreamRule rule = STREAM_RULES.get(stream);
        return rule == null ? Map.of() : rule.allowedTx();
    }

    /** 测试用：全部登记了规则的流。 */
    static List<AssetStream> ruledStreams() {
        return List.copyOf(STREAM_RULES.keySet());
    }
}
