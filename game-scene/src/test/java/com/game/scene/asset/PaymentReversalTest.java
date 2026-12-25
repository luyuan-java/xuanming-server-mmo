package com.game.scene.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.asset.AssetOpSignatures;
import com.game.api.asset.AssetRpc;
import com.game.api.proto.AssetBundle;
import com.game.api.proto.AssetCurrency;
import com.game.api.proto.AssetItem;
import com.game.api.proto.AssetOpRequest;
import com.game.api.proto.AssetOpResponse;
import com.game.api.proto.AssetOutcome;
import com.game.api.proto.AssetStream;
import com.game.api.proto.PlayerEnter;
import com.game.player.store.asset.AssetSeqState;
import com.game.player.store.state.BagItemState;
import com.game.player.store.state.BagState;
import com.game.player.store.state.PlayerState;
import com.game.scene.audit.AssetAudit.Reason;
import com.game.scene.audit.GainAnomalyDetector;
import com.game.scene.bag.BagService;
import com.game.scene.bag.TestBagTables;
import com.game.scene.currency.CurrencyService;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.player.BagType;
import com.game.scene.player.ItemCatalog.ItemSpec;
import com.game.scene.player.Wallet;
import com.game.scene.testing.Contracts;
import com.game.scene.testing.FakePlayerRepository;
import com.game.scene.testing.FakeSceneTables;
import com.game.scene.testing.ManualClock;
import com.game.scene.testing.RecordingAssetAudit;
import com.game.scene.testing.RecordingSink;
import com.game.scene.world.PlayerData;
import com.game.scene.world.PlayerSnapshots;
import com.game.scene.world.Scene;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import com.game.scene.world.Vec3;
import com.google.protobuf.UnknownFieldSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 付款撤销扣回（流水原因 31）：存进仓库、穿上身、绑定的都扣得到；押在战斗里与版本错位只重投、不记终局。对应 C++ asset_op_system.cpp ApplyDebit。 */
class PaymentReversalTest {

    private static final long PLAYER = 1001;
    private static final long EPOCH = 1_700_000_000_000L;
    private static final int TRADE_DEBIT = AssetStream.ASSET_STREAM_TRADE_DEBIT_VALUE;
    private static final int SELL = 3;
    private static final int REVERSAL = 31;
    private static final int STACK = 10;
    private static final int SINGLE = 1;
    private static final int GEAR = 2;
    private static final int GEAR_KIND = 5;

    private final ManualClock clock = new ManualClock();
    private final RecordingAssetAudit audit = new RecordingAssetAudit();
    private final CurrencyService currency = new CurrencyService(audit, GainAnomalyDetector.off(), SceneMetrics.noop(), clock);
    private final BagService bags = new BagService(TestBagTables.of(Map.of(
            STACK, new ItemSpec(STACK, 999, 0), SINGLE, new ItemSpec(SINGLE, 1, 0), GEAR, new ItemSpec(GEAR, 1, GEAR_KIND)),
            Map.of(GEAR_KIND, List.of(0))), count -> null, audit, GainAnomalyDetector.off(), SceneMetrics.noop());
    private final AtomicInteger wornRemoved = new AtomicInteger();
    private ScenePlayer player;
    private AssetOpService service;

    private void start(BagItemState.Builder... items) {
        BagState.Builder bag = BagState.newBuilder();
        for (int i = 0; i < items.length; i++) {
            bag.addItems(items[i].setAcquireSeq(i + 1));
        }
        FakePlayerRepository repo = new FakePlayerRepository();
        SceneWorld world = new SceneWorld(new FakeSceneTables(), Contracts.IDS, new RecordingSink(), repo,
                new AtomicLong(9000)::incrementAndGet, clock, SceneMetrics.noop(), AssetOpService::checkLedgerOnLoad,
                PlayerSnapshots.NONE);
        Scene scene = world.createScene(1);
        repo.put(new PlayerData(PLAYER, 1, 1, 1, "", 1, 1, new Vec3(5, 5, 0), PlayerState.newBuilder().setBag(bag).build()));
        world.onPlayerEnter(1, PlayerEnter.newBuilder().setSessionId(11).setPlayerId(PLAYER).setSceneId(scene.sceneId())
                .setOwnerEpoch(1).build());
        repo.completeAll();
        player = world.playerById(PLAYER);
        bags.initializeOnLoad(player);
        service = new AssetOpService(world, currency, bags, new AssetOpAuth(c -> AssetOpAuthTest.SECRET), clock)
                .withOnWornRemoved(p -> wornRemoved.incrementAndGet());
    }

    private static BagItemState.Builder item(BagType bag, long guid, int config, int size) {
        return BagItemState.newBuilder().setBagType(bag.code()).setItemUuid(guid).setConfigId(config).setStackSize(size);
    }

    private AssetOpResponse debit(long seq, int txType, AssetBundle.Builder bundle) {
        return service.handle(AssetRpc.DEBIT, AssetOpSignatures.sign(AssetRpc.DEBIT, AssetOpRequest.newBuilder()
                .setPlayerId(PLAYER).setStream(AssetStream.ASSET_STREAM_TRADE_DEBIT).setStreamEpoch(EPOCH).setSeq(seq)
                .setTxType(txType).setCorrelationId(700 + seq).setBundle(bundle).build(),
                AssetOpSignatures.CALLER_TRADE, AssetOpAuthTest.SECRET, clock.epochMillis()));
    }

    @Test
    void 官方商品发绑定灵石_交易发放流照收() {
        start();
        AssetOpResponse r = service.handle(AssetRpc.CREDIT, AssetOpSignatures.sign(AssetRpc.CREDIT, AssetOpRequest.newBuilder()
                .setPlayerId(PLAYER).setStream(AssetStream.ASSET_STREAM_TRADE_CREDIT).setStreamEpoch(EPOCH).setSeq(1)
                .setTxType(4).setCorrelationId(701)
                .setBundle(AssetBundle.newBuilder().addCurrencies(money(Wallet.BOUND_DIAMOND, 60))).build(),
                AssetOpSignatures.CALLER_TRADE, AssetOpAuthTest.SECRET, clock.epochMillis()));
        assertThat(r.getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        assertThat(player.wallet().balance(Wallet.BOUND_DIAMOND)).isEqualTo(60);
    }

    private static AssetBundle.Builder items(int config, int count) {
        return AssetBundle.newBuilder().addItems(AssetItem.newBuilder().setConfigId(config).setCount(count));
    }

    private static AssetCurrency money(int type, long amount) {
        return AssetCurrency.newBuilder().setCurrencyType(type).setAmount(amount).build();
    }

    private void assertRetriedWithoutLedger(AssetOpResponse response, int reason, long seq) {
        assertThat(response.getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_RETRY);
        assertThat(response.getReason()).isEqualTo(reason);
        assertThat(player.assetLedger().classify(TRADE_DEBIT, EPOCH, seq)).isEqualTo(AssetSeqState.UNSEEN);
    }

    @Test
    void 绑定的_仓库里的_临时格里的_穿在身上的都扣得到_脱下装备要重算属性() {
        start(item(BagType.INVENTORY, 101, STACK, 3).setBound(true), item(BagType.WAREHOUSE, 102, STACK, 4),
                item(BagType.TEMPORARY, 103, STACK, 5), item(BagType.EQUIPMENT, 900, GEAR, 1));

        AssetOpResponse r = debit(1, REVERSAL, items(STACK, 9)
                .addItems(AssetItem.newBuilder().setConfigId(GEAR).setCount(1)));

        assertThat(r.getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        assertThat(r.getSnapshot().getItemsCount()).as("按数量扣，不带实例原件").isZero();
        assertThat(player.bags().bag(BagType.INVENTORY).total(STACK)).isZero();
        assertThat(player.bags().bag(BagType.WAREHOUSE).total(STACK)).isZero();
        assertThat(player.bags().bag(BagType.TEMPORARY).total(STACK)).as("最后扣到的包里剩 3+4+5-9").isEqualTo(3);
        assertThat(player.bags().bag(BagType.EQUIPMENT).items()).isEmpty();
        assertThat(wornRemoved).hasValue(1);
        assertThat(audit.items).allSatisfy(row -> {
            assertThat(row.gained()).isFalse();
            assertThat(row.reason()).isEqualTo(Reason.PAYMENT_REVERSAL);
            assertThat(row.correlationId()).isEqualTo(701);
        });
        assertThat(audit.items).extracting(RecordingAssetAudit.Item::itemUuid).containsExactlyInAnyOrder(101L, 102L, 103L, 900L);
    }

    @Test
    void 不可叠加物按实例号从小到大扣_先背包后仓库_没动装备栏就不重算() {
        start(item(BagType.INVENTORY, 30, SINGLE, 1), item(BagType.INVENTORY, 20, SINGLE, 1), item(BagType.WAREHOUSE, 5, SINGLE, 1));

        assertThat(debit(1, REVERSAL, items(SINGLE, 2)).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);

        assertThat(audit.items).extracting(RecordingAssetAudit.Item::itemUuid).containsExactly(20L, 30L);
        assertThat(player.bags().bag(BagType.WAREHOUSE).item(5)).isNotNull();
        assertThat(wornRemoved).hasValue(0);
    }

    @Test
    void 撤销可以扣绑定货币和多种货币_普通寄售仍禁绑定货币与不可叠加物() {
        start(item(BagType.INVENTORY, 20, SINGLE, 1));
        currency.add(player, Wallet.DIAMOND, 50, Reason.GM_GRANT);
        currency.add(player, Wallet.BOUND_DIAMOND, 50, Reason.GM_GRANT);
        AssetBundle.Builder both = AssetBundle.newBuilder().addCurrencies(money(Wallet.DIAMOND, 10))
                .addCurrencies(money(Wallet.BOUND_DIAMOND, 20));

        assertThat(debit(1, SELL, both).getReason()).isEqualTo(AssetOpService.INVALID_BUNDLE);
        assertThat(debit(2, SELL, items(SINGLE, 1)).getReason()).isEqualTo(AssetOpService.INVALID_BUNDLE);
        assertThat(debit(3, REVERSAL, both).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);

        assertThat(player.wallet().balance(Wallet.DIAMOND)).isEqualTo(40);
        assertThat(player.wallet().balance(Wallet.BOUND_DIAMOND)).isEqualTo(30);
    }

    @Test
    void 真不够是终局拒绝_一件不动_币不够排在物品之前判() {
        start(item(BagType.INVENTORY, 101, STACK, 3), item(BagType.WAREHOUSE, 102, STACK, 4));

        AssetOpResponse poor = debit(1, REVERSAL, items(STACK, 8).addCurrencies(money(Wallet.DIAMOND, 1)));
        assertThat(poor.getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_REJECTED);
        assertThat(poor.getReason()).isEqualTo(AssetOpService.CURRENCY_INSUFFICIENT);
        AssetOpResponse few = debit(2, REVERSAL, items(STACK, 8));
        assertThat(few.getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_REJECTED);
        assertThat(few.getReason()).isEqualTo(AssetOpService.INVALID_BUNDLE);

        assertThat(player.bags().bag(BagType.INVENTORY).total(STACK)).isEqualTo(3);
        assertThat(player.bags().bag(BagType.WAREHOUSE).total(STACK)).isEqualTo(4);
        assertThat(audit.items).isEmpty();
    }

    @Test
    void 差的押在未结算的战斗里_重投不记账_释放后同一序号照扣() {
        start(item(BagType.INVENTORY, 101, STACK, 3), item(BagType.WAREHOUSE, 102, STACK, 1));
        assertThat(player.battleReservations().reserve(77, clock.epochMillis() + 60_000, Map.of(STACK, 2L),
                player.bags().bag(BagType.INVENTORY))).isTrue();

        assertRetriedWithoutLedger(debit(1, REVERSAL, items(STACK, 3)), AssetOpService.IN_BATTLE, 1);
        assertThat(player.bags().bag(BagType.INVENTORY).total(STACK)).isEqualTo(3);
        assertThat(debit(2, REVERSAL, items(STACK, 2)).getOutcome()).as("没押住的那份够就扣").isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        assertThat(player.bags().bag(BagType.INVENTORY).total(STACK)).as("押着的 2 个留在背包").isEqualTo(2);

        player.battleReservations().release(77);
        assertThat(debit(1, REVERSAL, items(STACK, 2)).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
    }

    @Test
    void 差的带着新版本字段_撤销与寄售都重投不记账() {
        UnknownFieldSet newer = UnknownFieldSet.newBuilder().addField(1001,
                UnknownFieldSet.Field.newBuilder().addVarint(1).build()).build();
        start(item(BagType.INVENTORY, 101, STACK, 3), item(BagType.INVENTORY, 102, STACK, 4).setUnknownFields(newer));

        assertRetriedWithoutLedger(debit(1, REVERSAL, items(STACK, 5)), BagService.VERSION_SKEW, 1);
        assertRetriedWithoutLedger(debit(2, SELL, items(STACK, 5)), BagService.VERSION_SKEW, 2);
        assertThat(debit(3, SELL, items(STACK, 8)).getOutcome()).as("算上它们也不够：真不够").isEqualTo(AssetOutcome.ASSET_OUTCOME_REJECTED);

        assertThat(debit(4, SELL, items(STACK, 3)).getOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED);
        assertThat(player.bags().bag(BagType.INVENTORY).item(102).size()).as("带新版本字段的堆一个不动").isEqualTo(4);
    }
}
