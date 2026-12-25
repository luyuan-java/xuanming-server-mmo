package com.game.guild.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.asset.AssetOpSignatures;
import com.game.api.proto.AssetBundle;
import com.game.api.proto.AssetCurrency;
import com.game.common.deadline.Deadline;
import com.game.guild.asset.GuildAssetStore.FinalizedOp;
import com.game.guild.metrics.GuildMetrics;
import com.game.guild.rules.GuildLimits;
import com.game.guild.store.pb.GuildAssetOpRow;
import com.game.guild.store.pb.GuildAssetOpStatus;
import com.game.player.store.asset.AssetLedgerRules;
import com.game.player.store.asset.PersistedAssetLedger;
import com.game.player.store.asset.PersistedAssetLedgerReader.Owned;
import com.game.player.store.asset.PersistedAssetLedgerReader.Ownership;
import com.game.player.store.asset.PersistedAssetLedgerReader.Read;
import com.game.player.store.state.AssetOpLedgerState;
import com.game.player.store.state.AssetOpReceiptState;
import com.game.player.store.state.AssetOpStreamLedgerState;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 自动放弃（照基线 abandon_test.go）：放弃不可逆，六条证据各缺一条都不能放弃，跳过的行要原样归还（租约、次数、下次时刻都不动）；
 * 账本里已有结局的按已见结局终结。
 */
class AssetOpAbandonTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final long EPOCH = 1_700_000_000_000L;
    private static final Duration ABANDON_AFTER = Duration.ofDays(180);
    private static final Duration SAFETY_GAP = Duration.ofHours(1);
    private static final long OLD = NOW - ABANDON_AFTER.toMillis() - 1;
    private static final AssetBundle GOLD = AssetBundle.newBuilder()
            .addCurrencies(AssetCurrency.newBuilder().setCurrencyType(0).setAmount(100)).build();
    /** 写权已释放、账本里没有这条流：scene 确定没见过这个序号。 */
    private static final Owned UNSEEN = new Owned(Ownership.RELEASED, new Read.Loaded(PersistedAssetLedger.empty()));

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final GuildMetrics metrics = new GuildMetrics(meters);
    private final InMemoryAssetStore store = new InMemoryAssetStore();
    private final AtomicInteger evidenceReads = new AtomicInteger();
    private volatile Owned evidence = UNSEEN;
    private AssetOpLoop loop;
    private AssetOpAbandon abandon;

    @BeforeEach
    void start() {
        AssetOpLoop.Config config = new AssetOpLoop.Config(Duration.ofHours(1), 100, 1, Duration.ofSeconds(10),
                Duration.ofMillis(2500), 1_000, Duration.ofSeconds(60), Duration.ofHours(1), 3, 5, Duration.ofMinutes(30));
        loop = new AssetOpLoop(config, store,
                (rpc, request, budget) -> CompletableFuture.failedFuture(new AssertionError("放弃轮不得发请求")),
                new PersistedLedgerReader(playerId -> evidence.ledger()), metrics, () -> NOW, Runnable::run, Runnable::run,
                new Random(7), () -> 0.5);
        loop.start();
        abandon = new AssetOpAbandon(loop, store, playerId -> {
            evidenceReads.incrementAndGet();
            return evidence;
        }, null, ABANDON_AFTER, SAFETY_GAP, metrics, () -> NOW);
    }

    @AfterEach
    void stop() {
        loop.stop(Duration.ofSeconds(5));
    }

    private static GuildAssetOpRow.Builder old(long opId) {
        return InMemoryAssetStore.pending(opId, 11, 1, GOLD).setCreatedMs(OLD).setUpdatedMs(OLD)
                .setLastSendMs(NOW - SAFETY_GAP.toMillis()).setAttempts(9).setNextAttemptMs(NOW + 60_000).setLastReason(27001);
    }

    private double skipped(String reason) {
        return meters.get("game.guild.assetop.abandon.skipped").tag("reason", reason).counter().count();
    }

    /** 放弃一轮：一行都没放弃，行只剩「领过又还回去」的痕迹。 */
    private void assertLeftAlone(GuildAssetOpRow row, String reason) {
        store.rows.clear();
        store.insert(row);
        double before = skipped(reason);
        assertThat(abandon.runOnce()).as(reason).isZero();
        assertThat(skipped(reason)).as(reason).isEqualTo(before + 1);
        GuildAssetOpRow after = store.row(row.getOpId());
        assertThat(after.toBuilder().setLeaseToken(row.getLeaseToken()).setUpdatedMs(row.getUpdatedMs()).build()).as(reason)
                .isEqualTo(row);
        assertThat(store.finalized).as(reason).isEmpty();
    }

    @Test
    void 六条证据齐全才放弃_保留最后一次答复作证据() {
        store.insert(old(1).build());
        assertThat(abandon.runOnce()).isEqualTo(1);
        GuildAssetOpRow row = store.row(1);
        assertThat(row.getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_ABANDONED);
        assertThat(row.getLastReason()).isEqualTo(27001);
        assertThat(store.finalized).extracting(FinalizedOp::status).containsExactly(AssetOpStatus.ABANDONED);
        assertThat(meters.get("game.guild.assetop.abandoned").tag("stream", "guild_debit").counter().count()).isEqualTo(1);
    }

    @Test
    void 缺第一条_不够老的行连领都不领() {
        store.insert(old(1).setCreatedMs(NOW - ABANDON_AFTER.toMillis()).build());
        assertThat(abandon.runOnce()).isZero();
        assertThat(store.journal).isEmpty();
        assertThat(evidenceReads).hasValue(0);
    }

    @Test
    void 缺第二条_租约在别人手里() {
        store.insert(old(1).setLeaseUntilMs(NOW + 5_000).setLeaseToken(77).build());
        assertThat(abandon.runOnce()).isZero();
        assertThat(skipped("lease_lost")).isEqualTo(1);
        assertThat(store.row(1).getLeaseToken()).isEqualTo(77);
        assertThat(evidenceReads).hasValue(0);
    }

    @Test
    void 缺第三条_写权没释放或没有玩家行() {
        evidence = new Owned(Ownership.HELD, new Read.Loaded(PersistedAssetLedger.empty()));
        assertLeftAlone(old(1).build(), "located");
        evidence = new Owned(Ownership.MISSING, new Read.Absent());
        assertLeftAlone(old(1).build(), "ledger_unknown");
    }

    @Test
    void 缺第四条_刚发过请求_上一个领取人的租约也算可能在发() {
        assertLeftAlone(old(1).setLastSendMs(NOW - SAFETY_GAP.toMillis() + 1).build(), "recent");
        // 领走之后进程死了：没有写回发送时刻，过期的租约折算成最晚可能的发送
        store.rows.clear();
        store.insert(old(1).setLeaseUntilMs(NOW - 1).build());
        assertThat(abandon.runOnce()).isZero();
        assertThat(skipped("recent")).isEqualTo(2);
    }

    @Test
    void 缺第五条_账本证明不了没见过() {
        evidence = new Owned(Ownership.RELEASED, new Read.Absent());
        assertLeftAlone(old(1).build(), "ledger_unknown");
        evidence = new Owned(Ownership.RELEASED, ledger(EPOCH + 1, 1, false));
        assertLeftAlone(old(1).build(), "ledger_unknown");
        evidence = new Owned(Ownership.RELEASED, new Read.Failed("parse", null));
        assertLeftAlone(old(1).build(), "ledger_error");
        evidence = new Owned(Ownership.UNKNOWN, new Read.Failed("mysql down", null));
        assertLeftAlone(old(1).build(), "ledger_error");
        // 同一个序号记着的是另一条指令：转人工
        evidence = new Owned(Ownership.RELEASED, ledger(EPOCH, 999, true));
        assertLeftAlone(old(1).build(), "ledger_unknown");
    }

    @Test
    void 缺第六条_提交前租约换了主人() {
        store.insert(old(1).build());
        abandon = new AssetOpAbandon(loop, store, playerId -> {
            store.rows.put(1L, store.row(1).toBuilder().setLeaseToken(77).build());
            return UNSEEN;
        }, null, ABANDON_AFTER, SAFETY_GAP, metrics, () -> NOW);
        assertThat(abandon.runOnce()).isZero();
        assertThat(store.row(1).getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING);
        assertThat(skipped("lease_lost")).isEqualTo(1);
    }

    @Test
    void 账本里已有结局的按已见结局终结_不算放弃() {
        evidence = new Owned(Ownership.RELEASED, ledger(EPOCH, 1, true));
        store.insert(old(1).build());
        assertThat(abandon.runOnce()).isZero();
        assertThat(store.row(1).getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_APPLIED);
        assertThat(store.finalized).extracting(FinalizedOp::origin).containsExactly(DeliveryOrigin.LOOP);
        assertThat(skipped("ledger_seen")).isEqualTo(1);
    }

    @Test
    void 提交失败只计数并归还租约() {
        store.insert(old(1).build());
        store.failure = new Deadline.DependencyException("mysql down");
        assertThat(abandon.runOnce()).isZero();
        assertThat(skipped("store_error")).isEqualTo(1);
        assertThat(store.row(1).getLeaseUntilMs()).isZero();
        assertThat(meters.get("game.guild.assetop.store.errors").tag("op", "abandon").counter().count()).isEqualTo(1);
    }

    /** 排在前面的行可能一直不满足条件，不接着翻的话后面的永远轮不到。 */
    @Test
    void 一轮一页接着翻_翻到底从头再来() {
        evidence = new Owned(Ownership.HELD, new Read.Absent());
        for (long id = 1; id <= GuildLimits.ASSET_ABANDON_BATCH + 1; id++) {
            store.insert(old(id).build());
        }
        for (int expected : new int[] {GuildLimits.ASSET_ABANDON_BATCH, 1, GuildLimits.ASSET_ABANDON_BATCH}) {
            evidenceReads.set(0);
            abandon.runOnce();
            assertThat(evidenceReads).hasValue(expected);
        }
    }

    @Test
    void 循环停下后不再开始下一行() {
        store.insert(old(1).build());
        loop.stop(Duration.ofSeconds(1));
        assertThat(abandon.runOnce()).isZero();
        assertThat(store.journal).isEmpty();
    }

    /** 流 1 的账本：序号 1 已应用（seen）或完全没见过，回执记着 correlation。 */
    private static Read ledger(long epoch, long correlation, boolean seen) {
        AssetOpStreamLedgerState.Builder stream = AssetOpStreamLedgerState.newBuilder().setStream(1).setStreamEpoch(epoch)
                .setMaxSeq(seen ? 1 : 0);
        for (int word = 0; word < AssetLedgerRules.WINDOW_WORDS; word++) {
            stream.addSeenBits(seen && word == 0 ? 1 : 0);
            stream.addAppliedBits(seen && word == 0 ? 1 : 0);
        }
        if (seen) {
            var request = new AssetOp(1, 11, 1, 1, epoch, correlation, 24, GOLD, 0, 0, 1, 0).request();
            stream.addReceipts(AssetOpReceiptState.newBuilder().setSeq(1).setCorrelationId(correlation)
                    .setRequestDigest(AssetOpSignatures.requestDigest(request)));
        }
        return new Read.Loaded(PersistedAssetLedger.restore(AssetOpLedgerState.newBuilder().addStreams(stream).build()));
    }
}
