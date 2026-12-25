package com.game.scene.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.asset.AssetRpc;
import com.game.api.proto.AssetAuth;
import com.game.api.proto.AssetBundle;
import com.game.api.proto.AssetCurrency;
import com.game.api.proto.AssetItem;
import com.game.api.proto.AssetOpRequest;
import com.game.api.proto.AssetOpResponse;
import com.game.api.proto.AssetOutcome;
import com.game.api.proto.AssetStream;
import com.game.api.proto.PlayerEnter;
import com.game.player.store.asset.AssetSeqState;
import com.game.player.store.state.AssetOpLedgerState;
import com.game.player.store.state.AssetOpStreamLedgerState;
import com.game.player.store.state.CurrencyDebtState;
import com.game.player.store.state.CurrencyState;
import com.game.player.store.state.PlayerState;
import com.game.scene.audit.AssetAudit;
import com.game.scene.audit.AssetAudit.Reason;
import com.game.scene.audit.GainAnomalyDetector;
import com.game.scene.bag.BagService;
import com.game.scene.bag.BagTables;
import com.game.scene.bag.TestBagTables;
import com.game.scene.currency.CurrencyService;
import com.game.scene.gainblock.GlobalGainBlocks;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.player.BagType;
import com.game.scene.player.ItemCatalog.ItemSpec;
import com.game.scene.player.ItemGuids;
import com.game.scene.testing.Contracts;
import com.game.scene.testing.FakePlayerRepository;
import com.game.scene.testing.FakeSceneTables;
import com.game.scene.testing.ManualClock;
import com.game.scene.testing.RecordingAssetAudit;
import com.game.scene.testing.RecordingAssetAudit.Currency;
import com.game.scene.testing.RecordingSink;
import com.game.scene.world.PlayerData;
import com.game.scene.world.PlayerRepository.ProgressResult;
import com.game.scene.world.PlayerSnapshots;
import com.game.scene.world.Scene;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import com.game.scene.world.Vec3;
import com.game.scene.world.WorldTestAccess;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 资产通道 scene 侧的统一流程，用例对应 mmorpg asset_op_system_test.cpp（Java 版没有的战斗 / 退出在途除外；冻结随批次 5.2 接入）。 */
class AssetOpServiceTest {

    private static final long LINK = 1;
    private static final int SESSION = 11;
    private static final long PLAYER = 1001;
    private static final long EPOCH = 1_700_000_000_000L;
    private static final int GOLD = 0;
    private static final int DIAMOND = 1;
    private static final int STACKABLE = 10;
    private static final int SINGLE = 1;
    /** 装备行被误配成可叠加（正式表不会有，资产通道仍要拦）。 */
    private static final int STACKABLE_GEAR = 11;

    private final ManualClock clock = new ManualClock();
    private final RecordingAssetAudit audit = new RecordingAssetAudit();
    /** 物品入包流水记下之后调用（测试在「预检之后、货币入账之前」插入状态变化）。 */
    private Runnable onItemGained = () -> {
    };
    private final AssetAudit hooked = new AssetAudit() {
        @Override
        public void currencyChanged(long playerId, int currencyType, long delta, long before, long after,
                                    Reason reason, long correlationId, String extra) {
            audit.currencyChanged(playerId, currencyType, delta, before, after, reason, correlationId, extra);
        }

        @Override
        public void itemGained(long playerId, long itemUuid, int configId, long quantity, Reason reason,
                               long correlationId, String extra) {
            audit.itemGained(playerId, itemUuid, configId, quantity, reason, correlationId, extra);
            onItemGained.run();
        }

        @Override
        public void itemDestroyed(long playerId, long itemUuid, int configId, long quantity, Reason reason,
                                  long correlationId, String extra) {
            audit.itemDestroyed(playerId, itemUuid, configId, quantity, reason, correlationId, extra);
        }
    };
    private final FakePlayerRepository repo = new FakePlayerRepository();
    private final AtomicLong guidSeq = new AtomicLong(5000);
    private final AtomicBoolean guidsExhausted = new AtomicBoolean();
    private final ItemGuids guids = count -> {
        if (guidsExhausted.get()) {
            return null;
        }
        long[] out = new long[count];
        for (int i = 0; i < count; i++) {
            out[i] = guidSeq.incrementAndGet();
        }
        return out;
    };
    private final BagTables tables = TestBagTables.of(Map.of(
            SINGLE, new ItemSpec(SINGLE, 1, 0),
            STACKABLE, new ItemSpec(STACKABLE, 999, 0),
            STACKABLE_GEAR, new ItemSpec(STACKABLE_GEAR, 999, 2)), Map.of());
    private final CurrencyService currency = new CurrencyService(hooked, GainAnomalyDetector.off(), SceneMetrics.noop(),
            clock);
    private final BagService bags = new BagService(tables, guids, hooked, GainAnomalyDetector.off(), SceneMetrics.noop());
    private SceneWorld world;
    private AssetOpService service;
    private ScenePlayer player;

    private void start(long ownerEpoch, PlayerState state) {
        world = new SceneWorld(new FakeSceneTables(), Contracts.IDS, new RecordingSink(), repo,
                new AtomicLong(9000)::incrementAndGet, clock, SceneMetrics.noop(), AssetOpService::checkLedgerOnLoad,
                PlayerSnapshots.NONE);
        Scene scene = world.createScene(1);
        repo.put(new PlayerData(PLAYER, ownerEpoch, 1, 1, "", 1, 1, new Vec3(5, 5, 0), state));
        world.onPlayerEnter(LINK, PlayerEnter.newBuilder().setSessionId(SESSION).setPlayerId(PLAYER)
                .setSceneId(scene.sceneId()).setOwnerEpoch(ownerEpoch).build());
        repo.completeAll();
        player = world.playerById(PLAYER);
        assertThat(player).isNotNull();
        service = new AssetOpService(world, currency, bags, new AssetOpAuth(c -> AssetOpAuthTest.SECRET), clock);
    }

    private void start() {
        start(1, PlayerState.getDefaultInstance());
    }

    private static AssetOpRequest.Builder request(AssetStream stream, int tx, long seq) {
        return AssetOpRequest.newBuilder().setPlayerId(PLAYER).setStream(stream).setSeq(seq).setStreamEpoch(EPOCH)
                .setTxType(tx).setCorrelationId(500 + seq)
                .setAuth(AssetAuth.newBuilder().setCaller(stream.getNumber() <= 2 ? "guild" : "trade"));
    }

    private static AssetOpRequest.Builder debit(long seq, long amount) {
        return request(AssetStream.ASSET_STREAM_GUILD_DEBIT, 24, seq).setBundle(AssetBundle.newBuilder()
                .addCurrencies(AssetCurrency.newBuilder().setCurrencyType(GOLD).setAmount(amount)));
    }

    private static AssetOpRequest.Builder credit(long seq, AssetBundle.Builder bundle) {
        return request(AssetStream.ASSET_STREAM_GUILD_CREDIT, 25, seq).setBundle(bundle);
    }

    private static AssetBundle.Builder gold(long amount) {
        return AssetBundle.newBuilder().addCurrencies(AssetCurrency.newBuilder().setCurrencyType(GOLD).setAmount(amount));
    }

    private AssetOpResponse call(AssetRpc rpc, AssetOpRequest.Builder request) {
        request.getAuthBuilder().setTimestampMs(clock.epochMillis());
        return service.handle(rpc, AssetOpAuthTest.signed(rpc.wireName(), request, AssetOpAuthTest.SECRET));
    }

    private static AssetOpResponse response(AssetOutcome outcome, int reason, boolean durable) {
        return AssetOpResponse.newBuilder().setOutcome(outcome).setReason(reason).setDurable(durable).build();
    }

    private void saveCompletes() {
        repo.takeProgress().complete(ProgressResult.SAVED);
    }

    private long gold() {
        return player.wallet().balance(GOLD);
    }

    // ------------------------------------------------------------------ 扣款

    @Test
    void 所有结局保留原请求身份_同序号更换载荷或关联号均UNKNOWN() {
        start();
        var applied = credit(1, gold(20));
        assertThat(call(AssetRpc.CREDIT, applied).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        saveCompletes();
        assertThat(call(AssetRpc.CREDIT, credit(1, gold(21))).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_UNKNOWN);
        assertThat(call(AssetRpc.CREDIT, credit(1, gold(20)).setCorrelationId(999)).getOutcome())
                .isEqualTo(AssetOutcome.ASSET_OUTCOME_UNKNOWN);
        assertThat(call(AssetRpc.CREDIT, applied).getDurable()).isTrue();
        assertThat(gold()).isEqualTo(20);

        assertThat(call(AssetRpc.DEBIT, debit(1, 30)).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_REJECTED);
        saveCompletes();
        assertThat(call(AssetRpc.DEBIT, debit(1, 10)).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_UNKNOWN);
        assertThat(call(AssetRpc.DEBIT, debit(1, 30)).getDurable()).isTrue();
        assertThat(player.assetLedger().receipt(1, EPOCH, 1).getSnapshotProto()).isEmpty();
    }

    @Test
    void 旧位图缺身份不能凭重投补写摘要_也不能重复应用() {
        start();
        assertThat(call(AssetRpc.CREDIT, credit(1, gold(20))).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        saveCompletes();
        var state = WorldTestAccess.persistentState(player);
        var legacy = state.toBuilder().setAssetLedger(state.getAssetLedger().toBuilder().setStreams(0,
                state.getAssetLedger().getStreams(0).toBuilder().clearReceipts())).build();
        start(2, legacy);
        assertThat(player.assetLedger().invalidReason()).isNull();
        assertThat(call(AssetRpc.CREDIT, credit(1, gold(20))).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_UNKNOWN);
        assertThat(gold()).isEqualTo(20);
        assertThat(player.assetLedger().receipt(2, EPOCH, 1)).isNull();
        assertThat(repo.pendingProgress()).isZero();
    }

    @Test
    void 扣款应用_落盘后重查报durable_不重扣() {
        start();
        currency.add(player, GOLD, 100, Reason.GM_GRANT);
        audit.currencies.clear();

        assertThat(call(AssetRpc.DEBIT, debit(1, 30))).isEqualTo(response(AssetOutcome.ASSET_OUTCOME_APPLIED, 0, false));
        assertThat(gold()).isEqualTo(70);
        assertThat(audit.currencies).containsExactly(new Currency(PLAYER, GOLD, -30, 100, 70, Reason.GUILD_DONATE, 501));
        assertThat(repo.pendingProgress()).as("记账后立刻请求存盘").isEqualTo(1);

        AssetOpResponse inFlight = call(AssetRpc.DEBIT, debit(1, 30));
        assertThat(inFlight).isEqualTo(response(AssetOutcome.ASSET_OUTCOME_APPLIED, 0, false));
        saveCompletes();
        assertThat(call(AssetRpc.DEBIT, debit(1, 30))).isEqualTo(response(AssetOutcome.ASSET_OUTCOME_APPLIED, 0, true));
        assertThat(gold()).isEqualTo(70);
        assertThat(audit.currencies).hasSize(1);

        // 已 durable 不再补存：过了限频间隔、内存又有了别的改动（补存会真的提交），重查仍不提交
        clock.advanceMillis(AssetOpService.RESAVE_MIN_INTERVAL_MS);
        currency.add(player, GOLD, 1, Reason.GM_GRANT);
        assertThat(call(AssetRpc.DEBIT, debit(1, 30))).isEqualTo(response(AssetOutcome.ASSET_OUTCOME_APPLIED, 0, true));
        assertThat(repo.pendingProgress()).as("已 durable 不再存盘").isZero();
        assertThat(gold()).isEqualTo(71);
    }

    @Test
    void 记账时已有存盘在途_那次存盘不算数_限频过后补存才durable() {
        start();
        currency.add(player, GOLD, 100, Reason.GM_GRANT);
        assertThat(call(AssetRpc.DEBIT, debit(1, 30)).getDurable()).isFalse();
        assertThat(repo.pendingProgress()).isEqualTo(1);
        // seq 2 记账时 seq 1 的存盘还在途：requestSave 回 IN_FLIGHT，在途那份快照里没有 seq 2
        assertThat(call(AssetRpc.DEBIT, debit(2, 10)).getDurable()).isFalse();
        assertThat(repo.pendingProgress()).isEqualTo(1);
        saveCompletes();

        assertThat(call(AssetRpc.DEBIT, debit(1, 30)).getDurable()).isTrue();
        assertThat(call(AssetRpc.DEBIT, debit(2, 10)).getDurable()).as("落盘的快照里没有 seq 2").isFalse();
        assertThat(repo.pendingProgress()).as("距上次请求不到 500ms").isZero();
        clock.advanceMillis(AssetOpService.RESAVE_MIN_INTERVAL_MS);
        assertThat(call(AssetRpc.DEBIT, debit(2, 10)).getDurable()).isFalse();
        assertThat(repo.pendingProgress()).as("补存").isEqualTo(1);
        saveCompletes();
        assertThat(call(AssetRpc.DEBIT, debit(2, 10)).getDurable()).isTrue();
        assertThat(gold()).isEqualTo(60);
    }

    @Test
    void 已有改动后又失败_记部分发放_首答与重查都带partial() {
        start();
        // 物品写入的那一刻封掉钻石（预检之后），后面的钻石入账失败：物品已发，只能记部分发放转人工
        onItemGained = () -> player.wallet().block(DIAMOND);
        AssetBundle.Builder bundle = AssetBundle.newBuilder()
                .addItems(AssetItem.newBuilder().setConfigId(STACKABLE).setCount(2))
                .addCurrencies(AssetCurrency.newBuilder().setCurrencyType(DIAMOND).setAmount(5));
        AssetOpResponse first = call(AssetRpc.CREDIT, credit(1, bundle.clone()));
        assertThat(first).isEqualTo(AssetOpResponse.newBuilder().setOutcome(AssetOutcome.ASSET_OUTCOME_APPLIED)
                .setReason(AssetOpService.PARTIAL_APPLIED).setPartial(true).build());
        assertThat(player.bags().bag(BagType.INVENTORY).total(STACKABLE)).isEqualTo(2);
        assertThat(player.wallet().balance(DIAMOND)).isZero();
        assertThat(player.assetLedger().isPartial(AssetStream.ASSET_STREAM_GUILD_CREDIT_VALUE, 1)).isTrue();

        saveCompletes();
        assertThat(call(AssetRpc.CREDIT, credit(1, bundle))).isEqualTo(AssetOpResponse.newBuilder()
                .setOutcome(AssetOutcome.ASSET_OUTCOME_APPLIED).setReason(AssetOpService.PARTIAL_APPLIED).setPartial(true)
                .setDurable(true).build());
        assertThat(player.bags().bag(BagType.INVENTORY).total(STACKABLE)).as("重查不重发").isEqualTo(2);
    }

    @Test
    void 余额不足_记REJECTED_结局固定() {
        start();
        currency.add(player, GOLD, 10, Reason.GM_GRANT);
        assertThat(call(AssetRpc.DEBIT, debit(1, 30))).isEqualTo(
                response(AssetOutcome.ASSET_OUTCOME_REJECTED, AssetOpService.CURRENCY_INSUFFICIENT, false));
        currency.add(player, GOLD, 100, Reason.GM_GRANT);
        saveCompletes();
        assertThat(call(AssetRpc.DEBIT, debit(1, 30))).isEqualTo(
                response(AssetOutcome.ASSET_OUTCOME_REJECTED, AssetOpService.CURRENCY_INSUFFICIENT, true));
        assertThat(gold()).isEqualTo(110);
    }

    @Test
    void 玩家不在本节点_NOT_HERE_不记账() {
        start();
        assertThat(call(AssetRpc.DEBIT, debit(1, 30).setPlayerId(PLAYER + 1))).isEqualTo(
                response(AssetOutcome.ASSET_OUTCOME_NOT_HERE, AssetOpService.PLAYER_NOT_HERE, false));
        assertThat(player.assetLedger().isPristine()).isTrue();
    }

    @Test
    void 中止占位_此后同seq永远拒绝_已应用的seq中止仍答应用() {
        start();
        currency.add(player, GOLD, 100, Reason.GM_GRANT);
        assertThat(call(AssetRpc.ABORT_DEBIT, debit(1, 30)).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_REJECTED);
        assertThat(call(AssetRpc.DEBIT, debit(1, 30))).extracting(AssetOpResponse::getOutcome, AssetOpResponse::getReason)
                .containsExactly(AssetOutcome.ASSET_OUTCOME_REJECTED, 0);
        assertThat(gold()).isEqualTo(100);

        assertThat(call(AssetRpc.DEBIT, debit(2, 30)).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        assertThat(call(AssetRpc.ABORT_DEBIT, debit(2, 30)).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        assertThat(gold()).isEqualTo(70);
    }

    @Test
    void 中止收全部流_不校验流水原因() {
        start();
        AssetOpRequest.Builder abort = request(AssetStream.ASSET_STREAM_GUILD_CREDIT, 0, 1);
        assertThat(call(AssetRpc.ABORT_DEBIT, abort).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_REJECTED);
    }

    @Test
    void 账本损坏_一律RETRY_27005_原样带回不改写() {
        AssetOpLedgerState corrupted = AssetOpLedgerState.newBuilder().addStreams(AssetOpStreamLedgerState.newBuilder()
                .setStream(1).setStreamEpoch(EPOCH)).build();
        start(1, PlayerState.newBuilder().setAssetLedger(corrupted).build());
        currency.add(player, GOLD, 100, Reason.GM_GRANT);
        assertThat(call(AssetRpc.DEBIT, debit(1, 30))).isEqualTo(
                response(AssetOutcome.ASSET_OUTCOME_RETRY, AssetOpService.BLOCKED, false));
        assertThat(gold()).isEqualTo(100);
        assertThat(WorldTestAccess.persistentState(player).getAssetLedger()).isEqualTo(corrupted);
    }

    // ------------------------------------------------------------------ 信封、验签、分类

    @Test
    void 信封非法_UNKNOWN_27004_不记账() {
        start();
        int bad = AssetOpService.INVALID_BUNDLE;
        assertThat(call(AssetRpc.DEBIT, debit(1, 30).setPlayerId(0))).isEqualTo(response(AssetOutcome.ASSET_OUTCOME_UNKNOWN, bad, false));
        assertThat(call(AssetRpc.DEBIT, debit(0, 30))).isEqualTo(response(AssetOutcome.ASSET_OUTCOME_UNKNOWN, bad, false));
        assertThat(call(AssetRpc.DEBIT, debit(1, 30).setStreamEpoch(0))).isEqualTo(response(AssetOutcome.ASSET_OUTCOME_UNKNOWN, bad, false));
        assertThat(call(AssetRpc.DEBIT, debit(1, 30).setStreamValue(9))).isEqualTo(response(AssetOutcome.ASSET_OUTCOME_UNKNOWN, bad, false));
        assertThat(call(AssetRpc.DEBIT, debit(1, 30).setStream(AssetStream.ASSET_STREAM_UNSPECIFIED)))
                .isEqualTo(response(AssetOutcome.ASSET_OUTCOME_UNKNOWN, bad, false));
        assertThat(call(AssetRpc.CREDIT, debit(1, 30))).as("扣款流上调发放").isEqualTo(response(AssetOutcome.ASSET_OUTCOME_UNKNOWN, bad, false));
        assertThat(call(AssetRpc.DEBIT, debit(1, 30).setTxType(25))).as("流水原因不在白名单").isEqualTo(response(AssetOutcome.ASSET_OUTCOME_UNKNOWN, bad, false));
        assertThat(player.assetLedger().isPristine()).isTrue();
    }

    @Test
    void 验签失败_UNKNOWN_27008_不记账_签对后照常应用() {
        start();
        currency.add(player, GOLD, 100, Reason.GM_GRANT);
        AssetOpRequest.Builder forged = debit(1, 30);
        forged.getAuthBuilder().setTimestampMs(clock.epochMillis());
        AssetOpRequest wrongKey = AssetOpAuthTest.signed("debit", forged, "another-secret-of-enough-length-xx");
        assertThat(service.handle(AssetRpc.DEBIT, wrongKey)).isEqualTo(
                response(AssetOutcome.ASSET_OUTCOME_UNKNOWN, AssetOpService.AUTH_FAILED, false));
        assertThat(player.assetLedger().isPristine()).isTrue();
        assertThat(call(AssetRpc.DEBIT, debit(1, 30)).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
    }

    @Test
    void 滑出窗口_跳号过远_旧纪元_都是UNKNOWN_0_不记账() {
        start();
        currency.add(player, GOLD, 10_000, Reason.GM_GRANT);
        long window = AssetOpLedger.WINDOW_BITS;
        assertThat(call(AssetRpc.DEBIT, debit(window, 1)).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        assertThat(call(AssetRpc.DEBIT, debit(2 * window, 1)).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        AssetOpLedgerState before = player.assetLedger().toState();
        assertThat(call(AssetRpc.DEBIT, debit(5, 1))).as("seq 5 已滑出窗口").isEqualTo(response(AssetOutcome.ASSET_OUTCOME_UNKNOWN, 0, false));
        assertThat(call(AssetRpc.DEBIT, debit(3 * window + 1, 1))).isEqualTo(response(AssetOutcome.ASSET_OUTCOME_UNKNOWN, 0, false));
        assertThat(call(AssetRpc.DEBIT, debit(2 * window + 1, 1).setStreamEpoch(EPOCH - 1)))
                .isEqualTo(response(AssetOutcome.ASSET_OUTCOME_UNKNOWN, 0, false));
        assertThat(player.assetLedger().toState()).isEqualTo(before);
        assertThat(gold()).isEqualTo(9_998);
    }

    @Test
    void 新纪元是新流水簿_同seq重新应用() {
        start();
        currency.add(player, GOLD, 100, Reason.GM_GRANT);
        assertThat(call(AssetRpc.DEBIT, debit(1, 30)).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        assertThat(call(AssetRpc.DEBIT, debit(1, 30).setStreamEpoch(EPOCH + 1)).getOutcome())
                .isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        assertThat(gold()).isEqualTo(40);
    }

    @Test
    void 暂时失败不重置纪元_旧纪元的结局还在() {
        start();
        currency.add(player, GOLD, 100, Reason.GM_GRANT);
        assertThat(call(AssetRpc.DEBIT, debit(1, 30)).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        // 新纪元的发放碰上背包满：RETRY，不得因此把旧纪元的账本清掉
        AssetOpRequest.Builder full = credit(1, AssetBundle.newBuilder()
                .addItems(AssetItem.newBuilder().setConfigId(SINGLE).setCount(101))).setStreamEpoch(EPOCH + 1);
        assertThat(call(AssetRpc.CREDIT, full).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_RETRY);
        assertThat(call(AssetRpc.DEBIT, debit(1, 30)).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        assertThat(gold()).isEqualTo(70);
    }

    // ------------------------------------------------------------------ 包内容

    @Test
    void 扣款包非法_记REJECTED_27004() {
        start();
        currency.add(player, GOLD, 100, Reason.GM_GRANT);
        int bad = AssetOpService.INVALID_BUNDLE;
        List<AssetBundle.Builder> bundles = List.of(
                AssetBundle.newBuilder(),
                gold(1).addCurrencies(AssetCurrency.newBuilder().setCurrencyType(1).setAmount(1)),
                gold(1).addItems(AssetItem.newBuilder().setConfigId(STACKABLE).setCount(1)),
                gold(0),
                gold(-1L),
                AssetBundle.newBuilder().addCurrencies(AssetCurrency.newBuilder().setCurrencyType(3).setAmount(1)),
                gold(1).addItemUuids(7),
                gold(1).setPetId(7));
        long seq = 1;
        for (AssetBundle.Builder bundle : bundles) {
            AssetOpResponse r = call(AssetRpc.DEBIT, debit(seq, 1).setBundle(bundle));
            assertThat(r.getOutcome()).as(bundle.toString()).isEqualTo(AssetOutcome.ASSET_OUTCOME_REJECTED);
            assertThat(r.getReason()).isEqualTo(bad);
            assertThat(player.assetLedger().classify(1, EPOCH, seq)).isEqualTo(AssetSeqState.REJECTED);
            seq++;
        }
        assertThat(gold()).isEqualTo(100);
    }

    @Test
    void 发放包非法_记REJECTED_27004() {
        start();
        List<AssetBundle.Builder> bundles = List.of(
                AssetBundle.newBuilder(),
                gold(1).addCurrencies(AssetCurrency.newBuilder().setCurrencyType(GOLD).setAmount(2)),
                AssetBundle.newBuilder().addItems(AssetItem.newBuilder().setConfigId(STACKABLE).setCount(1))
                        .addItems(AssetItem.newBuilder().setConfigId(STACKABLE).setCount(2)),
                AssetBundle.newBuilder().addItems(AssetItem.newBuilder().setConfigId(STACKABLE).setCount(0)),
                AssetBundle.newBuilder().addItems(AssetItem.newBuilder().setConfigId(STACKABLE).setCount(4096))
                        .addItems(AssetItem.newBuilder().setConfigId(SINGLE).setCount(1)),
                // 配置号 0 在哪个版本上都是坏包；同包里还有本节点不认识的配置号也照记终局
                AssetBundle.newBuilder().addItems(AssetItem.newBuilder().setConfigId(777).setCount(1))
                        .addItems(AssetItem.newBuilder().setCount(1)),
                gold(1).addItemUuids(1));
        long seq = 1;
        for (AssetBundle.Builder bundle : bundles) {
            AssetOpResponse r = call(AssetRpc.CREDIT, credit(seq++, bundle));
            assertThat(r.getOutcome()).as(bundle.toString()).isEqualTo(AssetOutcome.ASSET_OUTCOME_REJECTED);
            assertThat(r.getReason()).isEqualTo(AssetOpService.INVALID_BUNDLE);
        }
        AssetBundle.Builder tooMany = AssetBundle.newBuilder();
        for (int i = 0; i < 17; i++) {
            tooMany.addItems(AssetItem.newBuilder().setConfigId(1000 + i).setCount(1));
        }
        assertThat(call(AssetRpc.CREDIT, credit(seq, tooMany)).getReason()).isEqualTo(AssetOpService.INVALID_BUNDLE);
        assertThat(gold()).isZero();
        assertThat(audit.items).isEmpty();
    }

    @Test
    void 不认识的字段_币种_物品_宝宝种类是版本错位_RETRY_1006_不记账不存盘() {
        start();
        service.withPetRules(tableId -> tableId == 6, tableId -> true, pets -> true);
        var newer = com.google.protobuf.UnknownFieldSet.newBuilder().addField(1001,
                com.google.protobuf.UnknownFieldSet.Field.newBuilder().addVarint(1).build()).build();
        var pet = com.game.player.store.state.PetEntry.newBuilder().setPetId(800).setPetTableId(99).setName("新种").setLevel(1).build();
        var item = com.game.player.store.state.BagItemState.newBuilder().setItemUuid(700).setConfigId(777).setStackSize(1).build();
        List<AssetOpRequest.Builder> requests = List.of(
                credit(1, gold(1)).setUnknownFields(newer),
                credit(1, gold(1).setUnknownFields(newer)),
                credit(1, AssetBundle.newBuilder().addCurrencies(AssetCurrency.newBuilder().setCurrencyType(-1).setAmount(1))),
                credit(1, AssetBundle.newBuilder().addItems(AssetItem.newBuilder().setConfigId(777).setCount(1))),
                request(AssetStream.ASSET_STREAM_TRADE_CREDIT, 4, 1).setBundle(AssetBundle.newBuilder().addItemInstances(
                        com.game.api.proto.AssetItemInstance.newBuilder().setItemUuid(700).setConfigId(777).setStackSize(1)
                                .setInstanceProto(item.toByteString()))),
                request(AssetStream.ASSET_STREAM_TRADE_CREDIT, 4, 1).setBundle(AssetBundle.newBuilder().setPetInstance(
                        com.game.api.proto.AssetPetInstance.newBuilder().setPetId(800).setPetTableId(99).setName("新种").setLevel(1)
                                .setInstanceProto(pet.toByteString()))));
        for (AssetOpRequest.Builder request : requests) {
            assertThat(call(AssetRpc.CREDIT, request)).as(request.toString())
                    .isEqualTo(response(AssetOutcome.ASSET_OUTCOME_RETRY, BagService.VERSION_SKEW, false));
        }
        assertThat(player.assetLedger().isPristine()).isTrue();
        assertThat(repo.pendingProgress()).isZero();
        assertThat(audit.items).isEmpty();
        assertThat(gold()).isZero();
    }

    @Test
    void 按数量扣出_每条至多4096件_装备与不可叠加物不按数量扣() {
        start();
        List<AssetBundle.Builder> bundles = List.of(
                AssetBundle.newBuilder().addItems(AssetItem.newBuilder().setConfigId(STACKABLE).setCount(4097)),
                AssetBundle.newBuilder().addItems(AssetItem.newBuilder().setCount(1)),
                AssetBundle.newBuilder().addItems(AssetItem.newBuilder().setConfigId(SINGLE).setCount(1)),
                AssetBundle.newBuilder().addItems(AssetItem.newBuilder().setConfigId(STACKABLE_GEAR).setCount(1)));
        long seq = 1;
        for (AssetBundle.Builder bundle : bundles) {
            assertThat(call(AssetRpc.DEBIT, request(AssetStream.ASSET_STREAM_TRADE_DEBIT, 3, seq++).setBundle(bundle)))
                    .as(bundle.toString()).isEqualTo(response(AssetOutcome.ASSET_OUTCOME_REJECTED, AssetOpService.INVALID_BUNDLE, false));
        }
    }

    // ------------------------------------------------------------------ 发放

    @Test
    void 发放物品与货币_一笔关联号_入人物背包() {
        start();
        AssetOpResponse r = call(AssetRpc.CREDIT, credit(1, gold(50)
                .addItems(AssetItem.newBuilder().setConfigId(STACKABLE).setCount(5))));
        assertThat(r).isEqualTo(response(AssetOutcome.ASSET_OUTCOME_APPLIED, 0, false));
        assertThat(gold()).isEqualTo(50);
        assertThat(player.bags().bag(BagType.INVENTORY).total(STACKABLE)).isEqualTo(5);
        assertThat(audit.currencies).containsExactly(new Currency(PLAYER, GOLD, 50, 0, 50, Reason.GUILD_SHOP, 501));
        assertThat(audit.items).singleElement().satisfies(item -> {
            assertThat(item.reason()).isEqualTo(Reason.GUILD_SHOP);
            assertThat(item.correlationId()).isEqualTo(501);
        });
    }

    @Test
    void 发放先抵补缴欠款_两条流水共用关联号且首尾相接() {
        PlayerState withDebt = PlayerState.newBuilder().setCurrency(CurrencyState.newBuilder()
                .addBalances(10).addBalances(0).addBalances(0)
                .addDebts(CurrencyDebtState.newBuilder().setCurrencyType(GOLD).setOwed(30))).build();
        start(1, withDebt);
        assertThat(call(AssetRpc.CREDIT, credit(1, gold(50))).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        assertThat(gold()).isEqualTo(30);
        assertThat(player.wallet().debt(GOLD)).isNull();
        assertThat(audit.currencies).containsExactly(
                new Currency(PLAYER, GOLD, 50, 10, 60, Reason.GUILD_SHOP, 501),
                new Currency(PLAYER, GOLD, -30, 60, 30, Reason.DEFERRED_CLAWBACK, 501, "{\"debt_remaining\":0}"));
    }

    @Test
    void 货币被封禁_全服或本人_记REJECTED_27005_物品也不发() {
        start();
        currency.applyGlobalBlocks(new GlobalGainBlocks(Set.of(GOLD), Set.of()));
        AssetBundle.Builder bundle = gold(5).addItems(AssetItem.newBuilder().setConfigId(STACKABLE).setCount(1));
        assertThat(call(AssetRpc.CREDIT, credit(1, bundle.clone()))).isEqualTo(
                response(AssetOutcome.ASSET_OUTCOME_REJECTED, AssetOpService.BLOCKED, false));
        currency.applyGlobalBlocks(GlobalGainBlocks.NONE);
        player.wallet().block(GOLD);
        assertThat(call(AssetRpc.CREDIT, credit(2, bundle)).getReason()).isEqualTo(AssetOpService.BLOCKED);
        assertThat(audit.items).isEmpty();
        assertThat(player.bags().bag(BagType.INVENTORY).total(STACKABLE)).isZero();
    }

    @Test
    void 物品被全服禁发_记REJECTED_27005() {
        start();
        bags.applyGlobalBlocks(new GlobalGainBlocks(Set.of(), Set.of(STACKABLE)));
        AssetOpResponse r = call(AssetRpc.CREDIT, credit(1, gold(5)
                .addItems(AssetItem.newBuilder().setConfigId(STACKABLE).setCount(1))));
        assertThat(r.getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_REJECTED);
        assertThat(r.getReason()).isEqualTo(AssetOpService.BLOCKED);
        assertThat(gold()).isZero();
    }

    @Test
    void 发放会让余额溢出_改动之前按坏包拒绝() {
        start();
        currency.add(player, GOLD, Long.MAX_VALUE - 1, Reason.GM_GRANT);
        AssetOpResponse r = call(AssetRpc.CREDIT, credit(1, gold(2)
                .addItems(AssetItem.newBuilder().setConfigId(STACKABLE).setCount(1))));
        assertThat(r.getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_REJECTED);
        assertThat(r.getReason()).isEqualTo(AssetOpService.INVALID_BUNDLE);
        assertThat(player.bags().bag(BagType.INVENTORY).total(STACKABLE)).isZero();
        assertThat(gold()).isEqualTo(Long.MAX_VALUE - 1);
    }

    @Test
    void 背包满_RETRY_27001_不记账_货币也不发() {
        start();
        AssetOpResponse r = call(AssetRpc.CREDIT, credit(1, gold(5)
                .addItems(AssetItem.newBuilder().setConfigId(SINGLE).setCount(101))));
        assertThat(r).isEqualTo(response(AssetOutcome.ASSET_OUTCOME_RETRY, AssetOpService.BAG_FULL, false));
        assertThat(gold()).isZero();
        assertThat(player.assetLedger().isPristine()).isTrue();
        assertThat(repo.pendingProgress()).isZero();
    }

    @Test
    void 物品guid发不出号_RETRY_0_不记账() {
        start();
        guidsExhausted.set(true);
        AssetOpResponse r = call(AssetRpc.CREDIT, credit(1, AssetBundle.newBuilder()
                .addItems(AssetItem.newBuilder().setConfigId(STACKABLE).setCount(1))));
        assertThat(r).isEqualTo(response(AssetOutcome.ASSET_OUTCOME_RETRY, 0, false));
        assertThat(player.assetLedger().isPristine()).isTrue();
        guidsExhausted.set(false);
        assertThat(call(AssetRpc.CREDIT, credit(1, AssetBundle.newBuilder()
                .addItems(AssetItem.newBuilder().setConfigId(STACKABLE).setCount(1)))).getOutcome())
                .isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
    }

    // ------------------------------------------------------------------ durable 与补存限频

    @Test
    void 已见未durable的重查_每500ms至多补存一次() {
        start();
        currency.add(player, GOLD, 100, Reason.GM_GRANT);
        call(AssetRpc.DEBIT, debit(1, 30));
        repo.takeProgress().complete(ProgressResult.FAILED);
        assertThat(player.persistedState()).as("结局不明，快照作废").isNull();

        clock.advanceMillis(100);
        assertThat(call(AssetRpc.DEBIT, debit(1, 30)).getDurable()).isFalse();
        assertThat(repo.pendingProgress()).as("距上次请求不到 500ms").isZero();
        clock.advanceMillis(400);
        assertThat(call(AssetRpc.DEBIT, debit(1, 30)).getDurable()).isFalse();
        assertThat(repo.pendingProgress()).isEqualTo(1);
        saveCompletes();
        assertThat(call(AssetRpc.DEBIT, debit(1, 30)).getDurable()).isTrue();
        assertThat(gold()).isEqualTo(70);
    }

    @Test
    void 中止占位落盘后报durable() {
        start();
        assertThat(call(AssetRpc.ABORT_DEBIT, debit(1, 30)).getDurable()).isFalse();
        saveCompletes();
        assertThat(call(AssetRpc.ABORT_DEBIT, debit(1, 30))).isEqualTo(response(AssetOutcome.ASSET_OUTCOME_REJECTED, 0, true));
    }

    @Test
    void 账本随存档往返_重新进场后已见结局照答且已durable() {
        start();
        currency.add(player, GOLD, 100, Reason.GM_GRANT);
        call(AssetRpc.DEBIT, debit(1, 30));
        call(AssetRpc.DEBIT, debit(2, 500));
        saveCompletes();
        PlayerState saved = WorldTestAccess.persistentState(player);
        assertThat(saved.hasAssetLedger()).isTrue();

        repo.put(new PlayerData(PLAYER, 2, 1, 1, "", 1, 1, new Vec3(5, 5, 0), saved));
        world.onPlayerLeave(LINK, com.game.api.proto.PlayerLeave.newBuilder().setSessionId(SESSION)
                .setPlayerId(PLAYER).build());
        start(2, saved);
        assertThat(call(AssetRpc.DEBIT, debit(1, 30))).isEqualTo(response(AssetOutcome.ASSET_OUTCOME_APPLIED, 0, true));
        assertThat(call(AssetRpc.DEBIT, debit(2, 500))).isEqualTo(
                response(AssetOutcome.ASSET_OUTCOME_REJECTED, AssetOpService.CURRENCY_INSUFFICIENT, true));
        assertThat(gold()).isEqualTo(70);
    }

    @Test
    void 没有归属围栏_RETRY_27003_不记账() {
        start(0, PlayerState.getDefaultInstance());
        currency.add(player, GOLD, 100, Reason.GM_GRANT);
        assertThat(call(AssetRpc.DEBIT, debit(1, 30))).isEqualTo(
                response(AssetOutcome.ASSET_OUTCOME_RETRY, AssetOpService.FROZEN, false));
        assertThat(call(AssetRpc.ABORT_DEBIT, debit(1, 30)).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_RETRY);
        assertThat(player.assetLedger().isPristine()).isTrue();
        assertThat(gold()).isEqualTo(100);
    }

    // ------------------------------------------------------------------ 冻结（批次 5.2，scene-handoff-spec §5.9）

    @Test
    void 冻结中未见seq的扣款发放中止都回RETRY_27003_不记账不改资产_计冻结拒绝() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        start();
        service = new AssetOpService(world, currency, bags, new AssetOpAuth(c -> AssetOpAuthTest.SECRET), clock,
                new SceneMetrics(meters));
        currency.add(player, GOLD, 100, Reason.GM_GRANT);
        audit.currencies.clear();
        PlayerState before = WorldTestAccess.persistentState(player);
        WorldTestAccess.startFreezing(player);

        AssetOpResponse retry = response(AssetOutcome.ASSET_OUTCOME_RETRY, AssetOpService.FROZEN, false);
        assertThat(call(AssetRpc.DEBIT, debit(1, 30))).isEqualTo(retry);
        assertThat(call(AssetRpc.CREDIT, credit(2, gold(5).addItems(
                AssetItem.newBuilder().setConfigId(STACKABLE).setCount(1))))).isEqualTo(retry);
        assertThat(call(AssetRpc.ABORT_DEBIT, debit(3, 30))).as("中止占位也是账本改动").isEqualTo(retry);

        assertThat(WorldTestAccess.persistentState(player)).isEqualTo(before);
        assertThat(player.assetLedger().isPristine()).isTrue();
        assertThat(audit.currencies).isEmpty();
        assertThat(audit.items).isEmpty();
        assertThat(repo.pendingProgress()).isZero();
        assertThat(meters.get("game.scene.frozen.rejections").tag("kind", "asset_op").counter().count()).isEqualTo(3);

        // 原地解冻（交出没提交）后同一 seq 重投照常应用
        WorldTestAccess.clearSwitch(player);
        assertThat(call(AssetRpc.DEBIT, debit(1, 30)).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        assertThat(gold()).isEqualTo(70);
    }

    @Test
    void 选目标中不冻结_照常应用() {
        start();
        currency.add(player, GOLD, 100, Reason.GM_GRANT);
        WorldTestAccess.startResolving(player);

        assertThat(call(AssetRpc.DEBIT, debit(1, 30))).isEqualTo(response(AssetOutcome.ASSET_OUTCOME_APPLIED, 0, false));
        assertThat(call(AssetRpc.CREDIT, credit(2, gold(5))).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        assertThat(gold()).isEqualTo(75);
    }

    @Test
    void 冻结中已见seq照常只读答复_不补存_不重办() {
        start();
        currency.add(player, GOLD, 100, Reason.GM_GRANT);
        call(AssetRpc.DEBIT, debit(1, 30));
        call(AssetRpc.DEBIT, debit(2, 500));
        repo.takeProgress().complete(ProgressResult.FAILED);
        clock.advanceMillis(AssetOpService.RESAVE_MIN_INTERVAL_MS);
        WorldTestAccess.startFreezing(player);

        assertThat(call(AssetRpc.DEBIT, debit(1, 30))).isEqualTo(response(AssetOutcome.ASSET_OUTCOME_APPLIED, 0, false));
        assertThat(call(AssetRpc.DEBIT, debit(2, 500))).isEqualTo(
                response(AssetOutcome.ASSET_OUTCOME_REJECTED, AssetOpService.CURRENCY_INSUFFICIENT, false));
        assertThat(call(AssetRpc.ABORT_DEBIT, debit(1, 30)).getOutcome()).as("已应用的 seq 中止仍答应用")
                .isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        assertThat(repo.pendingProgress()).as("冻结中不补存：交出就是唯一的写").isZero();
        assertThat(gold()).isEqualTo(70);

        // 冻结中的重查不占补存限频：原地解冻后的第一次重查立即补存
        WorldTestAccess.clearSwitch(player);
        assertThat(call(AssetRpc.DEBIT, debit(1, 30)).getDurable()).isFalse();
        assertThat(repo.pendingProgress()).isEqualTo(1);
    }

    @Test
    void 流规则表覆盖除UNSPECIFIED外的全部流() {
        for (AssetStream stream : AssetStream.values()) {
            if (stream == AssetStream.ASSET_STREAM_UNSPECIFIED || stream == AssetStream.UNRECOGNIZED) {
                continue;
            }
            assertThat(AssetOpService.ruledStreams()).as(stream.name()).contains(stream);
            assertThat(com.game.player.store.asset.AssetLedgerRules.isValidStream(stream.getNumber())).isTrue();
        }
        assertThat(AssetOpService.allowedTx(AssetStream.ASSET_STREAM_TRADE_CREDIT))
                .containsOnlyKeys(4, 1, 30);
        assertThat(AssetOpService.allowedTx(AssetStream.ASSET_STREAM_GUILD_CREDIT))
                .containsOnlyKeys(25, 26, 42, 43, 63, 64);
    }

    /** 同 mmorpg asset_op_system_test 的 BountyRefund* / EmblemRefund*。 */
    @Test
    void 帮会两种退款不判获取封禁_但包里只许恰好一条货币() {
        start();
        currency.applyGlobalBlocks(new GlobalGainBlocks(Set.of(GOLD, DIAMOND), Set.of()));
        assertThat(currency.block(player, GOLD)).isZero();
        AssetStream guildCredit = AssetStream.ASSET_STREAM_GUILD_CREDIT;
        assertThat(call(AssetRpc.CREDIT, request(guildCredit, 43, 1).setBundle(gold(5)))).as("领赏是新增获得，照常判封禁")
                .isEqualTo(response(AssetOutcome.ASSET_OUTCOME_REJECTED, AssetOpService.BLOCKED, false));

        assertThat(call(AssetRpc.CREDIT, request(guildCredit, 63, 2).setBundle(gold(40))).getOutcome())
                .isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        assertThat(call(AssetRpc.CREDIT, request(guildCredit, 64, 3).setBundle(AssetBundle.newBuilder()
                .addCurrencies(AssetCurrency.newBuilder().setCurrencyType(DIAMOND).setAmount(7)))).getOutcome())
                .isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        assertThat(audit.currencies).extracting(Currency::reason)
                .containsExactly(Reason.GUILD_BOUNTY_REFUND, Reason.GUILD_EMBLEM_REFUND);

        long seq = 4;
        for (int tx : new int[] {63, 64}) {
            for (AssetBundle.Builder bundle : List.of(
                    gold(5).addItems(AssetItem.newBuilder().setConfigId(STACKABLE).setCount(1)),
                    gold(5).addCurrencies(AssetCurrency.newBuilder().setCurrencyType(DIAMOND).setAmount(1)),
                    AssetBundle.newBuilder().addItems(AssetItem.newBuilder().setConfigId(STACKABLE).setCount(1)))) {
                assertThat(call(AssetRpc.CREDIT, request(guildCredit, tx, seq++).setBundle(bundle)))
                        .as(tx + " " + bundle)
                        .isEqualTo(response(AssetOutcome.ASSET_OUTCOME_REJECTED, AssetOpService.INVALID_BUNDLE, false));
            }
        }
        assertThat(gold()).isEqualTo(40);
        assertThat(player.wallet().balance(DIAMOND)).isEqualTo(7);
        assertThat(audit.items).isEmpty();
    }

    @Test
    void 交易退回本人托管资产不受全服与单人获取封禁约束_成交所得仍判封禁() {
        start();
        // 同时施加全服 + 单人货币与物品封禁（涵盖可叠加物品与唯一实例物品）
        GlobalGainBlocks blocks = new GlobalGainBlocks(Set.of(GOLD), Set.of(STACKABLE, SINGLE));
        currency.applyGlobalBlocks(blocks);
        bags.applyGlobalBlocks(blocks);
        assertThat(currency.block(player, GOLD)).isZero();
        assertThat(bags.blockItemGain(player, STACKABLE)).isZero();
        assertThat(bags.blockItemGain(player, SINGLE)).isZero();

        // 1. 成交所得（TX_AUCTION_BUY = 4）被获取封禁终局拒绝
        var buyCurrency = request(AssetStream.ASSET_STREAM_TRADE_CREDIT, 4, 1).setBundle(gold(50));
        assertThat(call(AssetRpc.CREDIT, buyCurrency))
                .isEqualTo(response(AssetOutcome.ASSET_OUTCOME_REJECTED, AssetOpService.BLOCKED, false));
        var buyItem = request(AssetStream.ASSET_STREAM_TRADE_CREDIT, 4, 2)
                .setBundle(AssetBundle.newBuilder().addItems(AssetItem.newBuilder().setConfigId(STACKABLE).setCount(3)));
        assertThat(call(AssetRpc.CREDIT, buyItem))
                .isEqualTo(response(AssetOutcome.ASSET_OUTCOME_REJECTED, AssetOpService.BLOCKED, false));
        assertThat(gold()).isZero();
        assertThat(player.bags().bag(BagType.INVENTORY).total(STACKABLE)).isZero();

        // 2. 退回本人托管资产（TX_AUCTION_RETURN = 30）：货币、可叠加物品、唯一实例物品均放行
        var instanceState = com.game.player.store.state.BagItemState.newBuilder()
                .setItemUuid(7777L).setConfigId(SINGLE).setStackSize(1).build();
        var instanceBundle = AssetBundle.newBuilder()
                .addCurrencies(AssetCurrency.newBuilder().setCurrencyType(GOLD).setAmount(50))
                .addItems(AssetItem.newBuilder().setConfigId(STACKABLE).setCount(3))
                .addItemInstances(com.game.api.proto.AssetItemInstance.newBuilder()
                        .setItemUuid(7777L).setConfigId(SINGLE).setStackSize(1)
                        .setInstanceProto(instanceState.toByteString()));
        var returnCredit = request(AssetStream.ASSET_STREAM_TRADE_CREDIT, 30, 3).setBundle(instanceBundle);
        assertThat(call(AssetRpc.CREDIT, returnCredit).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        assertThat(gold()).isEqualTo(50);
        assertThat(player.bags().bag(BagType.INVENTORY).total(STACKABLE)).isEqualTo(3);
        assertThat(player.bags().bag(BagType.INVENTORY).item(7777L)).isNotNull();

        // 3. 战书预扣退还（JIANGHU_DUEL_REFUND）同样不受全服与单人货币获取封禁约束
        assertThat(currency.add(player, GOLD, 25, Reason.JIANGHU_DUEL_REFUND).ok()).isTrue();
        assertThat(gold()).isEqualTo(75);
    }
}
