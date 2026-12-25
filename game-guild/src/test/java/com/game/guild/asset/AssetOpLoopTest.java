package com.game.guild.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.asset.AssetRpc;
import com.game.api.proto.AssetBundle;
import com.game.api.proto.AssetCurrency;
import com.game.api.proto.AssetOutcome;
import com.game.common.deadline.Deadline;
import com.game.discovery.asset.PendingClass;
import com.game.discovery.workshard.GaugeFreshness;
import com.game.guild.asset.AssetOpCaller.Delivery;
import com.game.guild.asset.AssetOpProcessor.Processed;
import com.game.guild.asset.GuildAssetStore.OpKey;
import com.game.guild.asset.GuildAssetStore.PendingGroup;
import com.game.guild.metrics.GuildMetrics;
import com.game.guild.store.pb.GuildAssetOpRow;
import com.game.guild.store.pb.GuildAssetOpStatus;
import com.game.player.store.asset.PersistedAssetLedger;
import com.game.player.store.asset.PersistedAssetLedgerReader.Read;
import com.game.player.store.state.AssetOpLedgerState;
import com.game.player.store.state.AssetOpRejectionState;
import com.game.player.store.state.AssetOpStreamLedgerState;
import com.google.protobuf.ByteString;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * 重投循环（照基线 reconcile_test.go / reconcile_budget_test.go；guild-economy-spec §11.2 AssetOpLoopTest）：过截止改发 Abort；落库在父预算耗尽后
 * 仍可用；租约丢失只计数；离线读只在 attempts ≥ 3 且本地 NOT_HERE 时发生、读到未见不终结、读到结论直接终结；27007 粘性；坏流号按 ALERT；
 * Tick 并发不超过 workers；毒行跳过；传输失败记 RETRY、不冒充 scene 答的 UNKNOWN；E10 抖动。
 */
class AssetOpLoopTest {

    static final long NOW = 1_700_000_100_000L;
    static final long BASE_MS = 1_000;
    static final Duration MAX_BACKOFF = Duration.ofSeconds(60);
    static final Duration OFFLINE_BACKOFF = Duration.ofMinutes(30);
    static final AssetBundle GOLD = AssetBundle.newBuilder()
            .addCurrencies(AssetCurrency.newBuilder().setCurrencyType(0).setAmount(100)).build();

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final GuildMetrics metrics = new GuildMetrics(meters);
    private final InMemoryAssetStore store = new InMemoryAssetStore();
    private final AtomicLong clock = new AtomicLong(NOW);
    private final Deque<Supplier<CompletableFuture<Delivery>>> deliveries = new ArrayDeque<>();
    private final List<AssetRpc> rpcs = Collections.synchronizedList(new ArrayList<>());
    private final List<Long> budgets = Collections.synchronizedList(new ArrayList<>());
    private final ExecutorService workers = Executors.newFixedThreadPool(4);
    private volatile Read ledgerRead = new Read.Absent();
    private final java.util.Map<Long, Read> ledgersByPlayer = new java.util.concurrent.ConcurrentHashMap<>();
    private final AtomicInteger ledgerReads = new AtomicInteger();
    private volatile double jitter = 0.5;

    @AfterEach
    void close() {
        workers.shutdownNow();
    }

    private AssetOpLoop loop(int workerCount, java.util.concurrent.Executor settle) {
        AssetOpLoop.Config config = new AssetOpLoop.Config(Duration.ofSeconds(2), 100, workerCount, Duration.ofSeconds(10),
                Duration.ofMillis(2500), BASE_MS, MAX_BACKOFF, Duration.ofHours(1), 3, 5, OFFLINE_BACKOFF);
        PersistedLedgerReader ledger = new PersistedLedgerReader(playerId -> {
            ledgerReads.incrementAndGet();
            return ledgersByPlayer.getOrDefault(playerId, ledgerRead);
        });
        return new AssetOpLoop(config, store, this::deliver, ledger, metrics, clock::get, workers, settle, new Random(7),
                () -> jitter);
    }

    private AssetOpLoop loop() {
        return loop(4, Runnable::run);
    }

    private CompletableFuture<Delivery> deliver(AssetRpc rpc, com.game.api.proto.AssetOpRequest request, Deadline budget) {
        rpcs.add(rpc);
        budgets.add(budget.remainingMillis());
        Supplier<CompletableFuture<Delivery>> next;
        synchronized (deliveries) {
            next = deliveries.size() > 1 ? deliveries.poll() : deliveries.peek();
        }
        return next == null ? CompletableFuture.completedFuture(Delivery.failed(new AssetDeliveryException("unscripted"))) : next.get();
    }

    private void reply(AssetOutcome outcome, boolean durable, int reason) {
        deliveries.add(() -> CompletableFuture.completedFuture(Delivery.answered(
                new AssetOpResult(outcome, reason, durable, false, false))));
    }

    private void reply(Delivery delivery) {
        deliveries.add(() -> CompletableFuture.completedFuture(delivery));
    }

    private AssetOp claimOne(GuildAssetOpRow row) {
        store.insert(row);
        return loop().claim(new OpKey(row.getOpId(), row.getPlayerId())).orElseThrow();
    }

    private double count(String name, String... tags) {
        return meters.get(name).tags(tags).counter().count();
    }

    // ================================================================ 方向

    @Test
    void 过了截止改发Abort_回占位拒绝终结为ABORTED() {
        AssetOp op = claimOne(InMemoryAssetStore.pending(1, 11, 1, GOLD).setDeadlineMs(NOW - 1).build());
        reply(AssetOutcome.ASSET_OUTCOME_REJECTED, true, 0);
        ledgerRead = ledgerWith(1_700_000_000_000L, 0, 1, 0, false);
        Processed p = loop().processClaimed(op);
        assertThat(rpcs).containsExactly(AssetRpc.ABORT_DEBIT);
        assertThat(p.finalized()).isTrue();
        assertThat(p.status()).isEqualTo(AssetOpStatus.ABORTED);
        assertThat(store.row(1).getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_ABORTED);
        assertThat(store.row(1).getNextAttemptMs()).as("终态行 next_attempt_ms = 终结时刻").isEqualTo(NOW);
        assertThat(count("game.guild.assetop.finalize", "stream", "guild_debit", "status", "aborted")).isEqualTo(1);
    }

    @Test
    void 截止未到按流方向发_扣款流发Debit_发放流发Credit() {
        AssetOp debit = claimOne(InMemoryAssetStore.pending(1, 11, 1, GOLD).setDeadlineMs(NOW + 60_000).build());
        AssetOp credit = claimOne(InMemoryAssetStore.pending(2, 11, 1, GOLD).setStream(2).setTxType(25).build());
        reply(AssetOutcome.ASSET_OUTCOME_APPLIED, true, 0);
        loop().processClaimed(debit);
        loop().processClaimed(credit);
        assertThat(rpcs).containsExactly(AssetRpc.DEBIT, AssetRpc.CREDIT);
        assertThat(budgets).allSatisfy(b -> assertThat(b).isLessThanOrEqualTo(1_800L));
    }

    @Test
    void 坏流号按ALERT重排_不猜方向_记UNKNOWN等人处理() {
        AssetOp op = claimOne(InMemoryAssetStore.pending(1, 11, 1, GOLD).setStream(9).setLastOutcome(3).setLastReason(27001)
                .build());
        Processed p = loop().processClaimed(op);
        assertThat(rpcs).isEmpty();
        assertThat(p.finalized()).isFalse();
        GuildAssetOpRow row = store.row(1);
        assertThat(row.getNextAttemptMs()).isEqualTo(NOW + MAX_BACKOFF.toMillis());
        assertThat(row.getLastOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_UNKNOWN_VALUE);
        assertThat(row.getLastReason()).isZero();
        assertThat(row.getAttempts()).isEqualTo(1);
        assertThat(count("game.guild.assetop.unknown", "stream", "other")).isEqualTo(1);
        assertThat(count("game.guild.assetop.reschedule", "stream", "other", "reason", "alert")).isEqualTo(1);
    }

    // ================================================================ Decide 各分支

    @Test
    void 传输失败按退避重投_记RETRY_不冒充scene答的UNKNOWN() {
        AssetOp op = claimOne(InMemoryAssetStore.pending(1, 11, 1, GOLD).setLastOutcome(AssetOutcome.ASSET_OUTCOME_UNKNOWN_VALUE)
                .setLastReason(AssetOpDecisions.REASON_PARTIAL_APPLIED).build());
        reply(Delivery.failed(new AssetDeliveryException("conn refused")));
        jitter = 0;
        assertThat(loop().processClaimed(op).result()).as("调用方看到的仍是没拿到答复").isNull();
        GuildAssetOpRow row = store.row(1);
        assertThat(row.getLastOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_RETRY_VALUE);
        assertThat(row.getLastReason()).as("部分发放的标记粘住").isEqualTo(AssetOpDecisions.REASON_PARTIAL_APPLIED);
        assertThat(row.getLastSendMs()).as("可能已经发出去").isEqualTo(NOW);
        assertThat(row.getAttempts()).isEqualTo(1);
        // E10：attempts 0、base 1 s、抖动 0 → 0.8 s
        assertThat(row.getNextAttemptMs()).isEqualTo(NOW + 800);
        assertThat(row.getLeaseUntilMs()).isZero();
        assertThat(count("game.guild.assetop.reschedule", "stream", "guild_debit", "reason", "retry")).isEqualTo(1);
    }

    @Test
    void 退避抖动正负20百分比() {
        assertThat(AssetOpDecisions.nextAttemptMs(NOW, 2, BASE_MS, MAX_BACKOFF.toMillis(), () -> 0.0)).isEqualTo(NOW + 3_200);
        assertThat(AssetOpDecisions.nextAttemptMs(NOW, 2, BASE_MS, MAX_BACKOFF.toMillis(), () -> 0.5)).isEqualTo(NOW + 4_000);
        assertThat(AssetOpDecisions.nextAttemptMs(NOW, 2, BASE_MS, MAX_BACKOFF.toMillis(), () -> 0.9999)).isBetween(NOW + 4_799,
                NOW + 4_800);
    }

    @Test
    void 有结局但未落盘_头一次500毫秒后用同一seq再查_还没落盘就退避() {
        AssetOp op = claimOne(InMemoryAssetStore.pending(1, 11, 1, GOLD).build());
        reply(AssetOutcome.ASSET_OUTCOME_APPLIED, false, 0);
        loop().processClaimed(op);
        GuildAssetOpRow row = store.row(1);
        assertThat(row.getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING);
        assertThat(row.getNextAttemptMs()).isEqualTo(NOW + 500);
        assertThat(row.getLastOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_APPLIED_VALUE);
        assertThat(count("game.guild.assetop.reschedule", "stream", "guild_debit", "reason", "await_durable")).isEqualTo(1);

        clock.addAndGet(500);
        loop().processClaimed(loop().claim(new OpKey(1, 11)).orElseThrow());
        assertThat(store.row(1).getNextAttemptMs()).as("一直证明不了的行不能每 500 毫秒投一次").isEqualTo(clock.get() + 2 * BASE_MS);
    }

    @Test
    void UNKNOWN按ALERT_最大退避后再来_永不终结() {
        AssetOp op = claimOne(InMemoryAssetStore.pending(1, 11, 1, GOLD).build());
        reply(AssetOutcome.ASSET_OUTCOME_UNKNOWN, false, AssetOpDecisions.REASON_AUTH_FAILED);
        loop().processClaimed(op);
        GuildAssetOpRow row = store.row(1);
        assertThat(row.getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING);
        assertThat(row.getNextAttemptMs()).isEqualTo(NOW + MAX_BACKOFF.toMillis());
        assertThat(row.getLastOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_UNKNOWN_VALUE);
        assertThat(count("game.guild.assetop.unknown", "stream", "guild_debit")).isEqualTo(1);
        assertThat(count("game.guild.assetop.reschedule", "stream", "guild_debit", "reason", "alert")).isEqualTo(1);
    }

    @Test
    void 结局翻转按ALERT_写下最新答复() {
        AssetOp op = claimOne(InMemoryAssetStore.pending(1, 11, 1, GOLD).build());
        reply(new Delivery(new AssetOpResult(AssetOutcome.ASSET_OUTCOME_REJECTED, 27000, true, false, false),
                new AssetOutcomeFlipException("flip")));
        Processed p = loop().processClaimed(op);
        assertThat(p.finalized()).isFalse();
        assertThat(store.row(1).getNextAttemptMs()).isEqualTo(NOW + MAX_BACKOFF.toMillis());
        assertThat(store.row(1).getLastOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_REJECTED_VALUE);
        assertThat(count("game.guild.assetop.unknown", "stream", "guild_debit")).as("翻转由调用方计 outcome_flip，不重复计 unknown")
                .isZero();
    }

    @Test
    void 部分发放码在行上是粘性的_重排强制写27007_终结落APPLIED_PARTIAL() {
        AssetOp op = claimOne(InMemoryAssetStore.pending(1, 11, 1, GOLD).setStream(2)
                .setLastReason(AssetOpDecisions.REASON_PARTIAL_APPLIED).build());
        reply(AssetOutcome.ASSET_OUTCOME_RETRY, false, AssetOpDecisions.REASON_BAG_FULL);
        loop().processClaimed(op);
        assertThat(store.row(1).getLastReason()).isEqualTo(AssetOpDecisions.REASON_PARTIAL_APPLIED);

        op = loop().claim(new OpKey(1, 11)).orElseThrow(() -> new AssertionError("租约已清，应能再领"));
        clock.addAndGet(60_000);
        op = loop().claim(new OpKey(1, 11)).orElse(op);
        deliveries.clear();
        reply(AssetOutcome.ASSET_OUTCOME_APPLIED, true, 0);
        ledgerRead = ledgerWith(2, 1_700_000_000_000L, 1, 0, 0, false);
        Processed p = loop().processClaimed(op);
        assertThat(p.status()).isEqualTo(AssetOpStatus.APPLIED_PARTIAL);
        assertThat(store.row(1).getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_APPLIED_PARTIAL);
    }

    @Test
    void 租约丢失只计数_不报错() {
        AssetOp op = claimOne(InMemoryAssetStore.pending(1, 11, 1, GOLD).build());
        // 别的副本在租约过期后领走：令牌换了
        store.rows.put(1L, store.row(1).toBuilder().setLeaseToken(12345).build());
        reply(AssetOutcome.ASSET_OUTCOME_RETRY, false, 0);
        Processed p = loop().processClaimed(op);
        assertThat(p.finalized()).isFalse();
        assertThat(count("game.guild.assetop.reschedule.lost", "stream", "guild_debit")).isEqualTo(1);
        assertThat(count("game.guild.assetop.reschedule", "stream", "guild_debit", "reason", "retry")).isZero();
    }

    @Test
    void 落库失败计store_errors_行留在PENDING() {
        AssetOp op = claimOne(InMemoryAssetStore.pending(1, 11, 1, GOLD).build());
        reply(AssetOutcome.ASSET_OUTCOME_APPLIED, true, 0);
        ledgerRead = ledgerWith(1_700_000_000_000L, 1, 0, 0, false);
        store.failure = new Deadline.DependencyException("mysql down");
        Processed p = loop().processClaimed(op);
        assertThat(p.finalized()).isFalse();
        assertThat(store.row(1).getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING);
        assertThat(count("game.guild.assetop.store.errors", "op", "finalize")).isEqualTo(1);
    }

    // ================================================================ 离线停放与落地唤醒

    /** 只有「确定不在线」才停放：节点失联、租约没续上时他可能马上就回来，停放半小时会白白拖慢。 */
    @Test
    void 玩家确实离线且试满次数才停放_其余照常退避() {
        AssetOpResult absent = new AssetOpResult(AssetOutcome.ASSET_OUTCOME_NOT_HERE, 0, false, false, true, true);
        record Case(String name, AssetOpResult answer, int attempts, long nextAttemptMs, String reason) {
        }
        List<Case> cases = List.of(
                new Case("离线且试满", absent, 5, NOW + OFFLINE_BACKOFF.toMillis(), "offline"),
                new Case("停放不随次数增长", absent, 40, NOW + OFFLINE_BACKOFF.toMillis(), "offline"),
                new Case("离线但没试满", absent, 4, NOW + 16_000, "retry"),
                new Case("持有者节点失联", AssetOpResult.localNotHere(), 40, NOW + MAX_BACKOFF.toMillis(), "retry"));
        for (int i = 0; i < cases.size(); i++) {
            Case c = cases.get(i);
            AssetOp op = claimOne(InMemoryAssetStore.pending(i + 1, 11, i + 1, GOLD).setAttempts(c.attempts()).build());
            deliveries.clear();
            reply(Delivery.answered(c.answer()));
            double before = count("game.guild.assetop.reschedule", "stream", "guild_debit", "reason", c.reason());
            assertThat(loop().processClaimed(op).finalized()).as(c.name()).isFalse();
            assertThat(store.row(i + 1).getNextAttemptMs()).as(c.name()).isEqualTo(c.nextAttemptMs());
            assertThat(count("game.guild.assetop.reschedule", "stream", "guild_debit", "reason", c.reason())).as(c.name())
                    .isEqualTo(before + 1);
        }
    }

    @Test
    void 落地唤醒立刻处理这名玩家停放中的行_不碰别人的() {
        long parkedUntil = NOW + OFFLINE_BACKOFF.toMillis();
        store.insert(InMemoryAssetStore.pending(1, 11, 1, GOLD).setNextAttemptMs(parkedUntil).setAttempts(6).build());
        store.insert(InMemoryAssetStore.pending(2, 12, 1, GOLD).setNextAttemptMs(parkedUntil).setAttempts(6).build());
        reply(AssetOutcome.ASSET_OUTCOME_APPLIED, true, 0);
        ledgerRead = ledgerWith(1_700_000_000_000L, 1, 0, 0, false);
        AssetOpLoop loop = loop();
        assertThat(loop.wakePlayer(11, Deadline.after(10_000))).as("循环没在跑就不开始任何一行").isZero();
        loop.start();
        try {
            assertThat(loop.wakePlayer(11, Deadline.after(10_000))).isEqualTo(1);
        } finally {
            loop.stop(Duration.ofSeconds(5));
        }
        assertThat(store.row(1).getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_APPLIED);
        assertThat(store.row(2).getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING);
        assertThat(store.finalized).extracting(GuildAssetStore.FinalizedOp::origin).as("玩家没在等回包，结果要推送")
                .containsExactly(DeliveryOrigin.LOOP);
    }

    @Test
    void 唤醒预算装不下一行就报错_列行失败计数并上抛() {
        AssetOpLoop loop = loop();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> loop.wakePlayer(11, Deadline.after(2_000)))
                .isInstanceOf(IllegalArgumentException.class);
        store.failure = new Deadline.DependencyException("mysql down");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> loop.wakePlayer(11, Deadline.after(10_000)))
                .isInstanceOf(Deadline.DependencyException.class);
        assertThat(count("game.guild.assetop.store.errors", "op", "wake_list")).isEqualTo(1);
    }

    // ================================================================ 离线读已落盘账本（E8）

    private static Read ledgerWith(long epoch, long appliedSeq, long rejectedSeq, int reason, boolean partial) {
        return ledgerWith(1, epoch, appliedSeq, rejectedSeq, reason, partial);
    }

    private static Read ledgerWith(int stream, long epoch, long appliedSeq, long rejectedSeq, int reason, boolean partial) {
        return ledgerWith(stream, epoch, appliedSeq, rejectedSeq, reason, partial, 11, 1);
    }

    /** 这些是循环调度的只读证明替身；实际到账由 scene 的独立真 TiDB 链测试验证。 */
    private static Read ledgerWith(int stream, long epoch, long appliedSeq, long rejectedSeq, int reason, boolean partial,
                                   long player, long correlation) {
        long[] seen = new long[com.game.player.store.asset.AssetLedgerRules.WINDOW_WORDS];
        long[] applied = new long[seen.length];
        AssetOpStreamLedgerState.Builder s = AssetOpStreamLedgerState.newBuilder().setStream(stream).setWatermark(0)
                .setStreamEpoch(epoch).setMaxSeq(Math.max(appliedSeq, rejectedSeq));
        if (appliedSeq > 0) {
            seen[0] |= 1L << (appliedSeq - 1);
            applied[0] |= 1L << (appliedSeq - 1);
            if (partial) {
                s.addPartialSeqs(appliedSeq);
            }
        }
        if (rejectedSeq > 0) {
            seen[0] |= 1L << (rejectedSeq - 1);
            if (reason != 0) {
                s.addRejections(AssetOpRejectionState.newBuilder().setSeq(rejectedSeq).setReasonTipId(reason));
            }
        }
        for (int i = 0; i < seen.length; i++) {
            s.addSeenBits(seen[i]);
            s.addAppliedBits(applied[i]);
        }
        long seq = appliedSeq != 0 ? appliedSeq : rejectedSeq;
        var request = com.game.api.proto.AssetOpRequest.newBuilder().setPlayerId(player).setStreamValue(stream)
                .setStreamEpoch(epoch).setSeq(seq).setCorrelationId(correlation).setTxType(24).setBundle(GOLD).build();
        s.addReceipts(com.game.player.store.state.AssetOpReceiptState.newBuilder().setSeq(seq).setCorrelationId(correlation)
                .setRequestDigest(com.game.api.asset.AssetOpSignatures.requestDigest(request)));
        return new Read.Loaded(PersistedAssetLedger.restore(AssetOpLedgerState.newBuilder().addStreams(s).build()));
    }

    @Test
    void 在线声称durable但SQL没有证据不得终结() {
        AssetOp op=claimOne(InMemoryAssetStore.pending(81,11,1,GOLD).build());
        reply(AssetOutcome.ASSET_OUTCOME_APPLIED,true,0);
        ledgerRead=new Read.Absent();
        assertThat(loop().processClaimed(op).finalized()).isFalse();
        assertThat(store.row(81).getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING);
        assertThat(ledgerReads).hasValue(1);
    }

    @Test
    void 在线拒绝也须SQL确认且SQL不可读只保留原操作() {
        reply(AssetOutcome.ASSET_OUTCOME_REJECTED,true,27000);
        ledgerRead=new Read.Failed("SQL不可用",null);
        AssetOp op=claimOne(InMemoryAssetStore.pending(82,11,1,GOLD).build());
        assertThat(loop().processClaimed(op).finalized()).isFalse();
        assertThat(store.row(82).getSeq()).isEqualTo(1);
    }

    @Test
    void 在线结局与SQL翻转不能终结() {
        reply(AssetOutcome.ASSET_OUTCOME_APPLIED,true,0);
        ledgerRead=ledgerWith(1,1_700_000_000_000L,0,1,27000,false,11,83);
        AssetOp op=claimOne(InMemoryAssetStore.pending(83,11,1,GOLD).build());
        assertThat(loop().processClaimed(op).finalized()).isFalse();
        assertThat(store.row(83).getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING);
    }

    @Test
    void SQL已确认可早于在线durable且SQL的partial不会降格() {
        reply(AssetOutcome.ASSET_OUTCOME_APPLIED,false,0);
        ledgerRead=ledgerWith(1,1_700_000_000_000L,1,0,0,true,11,84);
        AssetOp op=claimOne(InMemoryAssetStore.pending(84,11,1,GOLD).build());
        assertThat(loop().processClaimed(op).status()).isEqualTo(AssetOpStatus.APPLIED_PARTIAL);
    }

    @Test
    void SQL位图没有摘要或摘要关联到另一操作时不能终结() {
        var op = claimOne(InMemoryAssetStore.pending(91, 11, 1, GOLD).build());
        reply(AssetOutcome.ASSET_OUTCOME_APPLIED, true, 0);
        ledgerRead = ledgerWith(1, op.streamEpoch(), 1, 0, 0, false, 11, 999);
        assertThat(loop().processClaimed(op).finalized()).isFalse();
        var stream = AssetOpStreamLedgerState.newBuilder().setStream(1).setStreamEpoch(op.streamEpoch()).setMaxSeq(1);
        for (int word = 0; word < com.game.player.store.asset.AssetLedgerRules.WINDOW_WORDS; word++)
            stream.addSeenBits(word == 0 ? 1 : 0).addAppliedBits(word == 0 ? 1 : 0);
        ledgerRead = new Read.Loaded(PersistedAssetLedger.restore(AssetOpLedgerState.newBuilder().addStreams(stream).build()));
        assertThat(loop().processClaimed(op).finalized()).isFalse();
        assertThat(store.row(91).getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING);
    }

    @Test
    void 在线SQL证明必须匹配原流纪元和序号() {
        reply(AssetOutcome.ASSET_OUTCOME_APPLIED, true, 0);
        List<Read> mismatched = List.of(ledgerWith(2, 1_700_000_000_000L, 1, 0, 0, false),
                ledgerWith(1_800_000_000_000L, 1, 0, 0, false), ledgerWith(1_700_000_000_000L, 2, 0, 0, false));
        long id = 85;
        for (Read evidence : mismatched) {
            ledgerRead = evidence;
            AssetOp op = claimOne(InMemoryAssetStore.pending(id++, 11, 1, GOLD).build());
            assertThat(loop().processClaimed(op).finalized()).isFalse();
        }
        assertThat(ledgerReads).hasValue(3);
    }

    @Test
    void 未装SQL读端时在线durable也只能保留未决() {
        reply(AssetOutcome.ASSET_OUTCOME_APPLIED, true, 0);
        AssetOp op = claimOne(InMemoryAssetStore.pending(88, 11, 1, GOLD).build());
        var withoutSql = new AssetOpLoop(loop().config(), store, this::deliver, null, metrics, clock::get, workers,
                Runnable::run, new Random(7), () -> 0.5);
        assertThat(withoutSql.processClaimed(op).finalized()).isFalse();
    }

    @Test
    void 旧服务只带partial原因码也不得降为全量终结() {
        reply(AssetOutcome.ASSET_OUTCOME_APPLIED, true, AssetOpDecisions.REASON_PARTIAL_APPLIED);
        ledgerRead = ledgerWith(2, 1_700_000_000_000L, 1, 0, 0, false, 11, 89);
        AssetOp op = claimOne(InMemoryAssetStore.pending(89, 11, 1, GOLD).setStream(2).build());
        assertThat(loop().processClaimed(op).status()).isEqualTo(AssetOpStatus.APPLIED_PARTIAL);
    }

    @Test
    void 首次partial标记在等待SQL期间持久保留重启后也不降格() {
        reply(Delivery.answered(new AssetOpResult(AssetOutcome.ASSET_OUTCOME_APPLIED, 0, false, true, false)));
        AssetOp op = claimOne(InMemoryAssetStore.pending(90, 11, 1, GOLD).setStream(2).build());
        assertThat(loop().processClaimed(op).finalized()).isFalse();
        assertThat(store.row(90).getLastReason()).isEqualTo(AssetOpDecisions.REASON_PARTIAL_APPLIED);
        clock.addAndGet(1000);
        ledgerRead = ledgerWith(2, 1_700_000_000_000L, 1, 0, 0, false, 11, 90);
        deliveries.clear();
        reply(AssetOutcome.ASSET_OUTCOME_APPLIED, true, 0);
        AssetOp recovered = loop().claim(new OpKey(90, 11)).orElseThrow();
        assertThat(loop().processClaimed(recovered).status()).isEqualTo(AssetOpStatus.APPLIED_PARTIAL);
    }

    private AssetOp offlineOp(long opId, long seq, int attempts) {
        return claimOne(InMemoryAssetStore.pending(opId, 11, seq, GOLD).setAttempts(attempts).build());
    }

    @Test
    void 离线读只在本地NOT_HERE且尝试够3次时发生() {
        reply(Delivery.answered(AssetOpResult.localNotHere()));
        ledgerRead = ledgerWith(1_700_000_000_000L, 1, 0, 0, false);
        loop().processClaimed(offlineOp(1, 1, 2));
        assertThat(ledgerReads).hasValue(0);
        assertThat(store.row(1).getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING);

        // scene 回的 NOT_HERE（不是本地合成）不读
        deliveries.clear();
        reply(AssetOutcome.ASSET_OUTCOME_NOT_HERE, false, AssetOpDecisions.REASON_PLAYER_NOT_HERE);
        loop().processClaimed(offlineOp(2, 1, 5));
        assertThat(ledgerReads).hasValue(0);

        deliveries.clear();
        reply(Delivery.answered(AssetOpResult.localNotHere()));
        ledgerRead = ledgerWith(1, 1_700_000_000_000L, 1, 0, 0, false, 11, 3);
        Processed p = loop().processClaimed(offlineOp(3, 1, 3));
        assertThat(ledgerReads).hasValue(1);
        assertThat(p.finalized()).isTrue();
        assertThat(p.status()).isEqualTo(AssetOpStatus.APPLIED);
        assertThat(store.row(3).getDurable()).isEqualTo(1);
        assertThat(count("game.guild.assetop.ledger.read", "result", "finalized")).isEqualTo(1);
    }

    @Test
    void 离线读到拒绝与部分发放都直接终结() {
        reply(Delivery.answered(AssetOpResult.localNotHere()));
        ledgerRead = ledgerWith(1_700_000_000_000L, 0, 2, 27000, false);
        Processed p = loop().processClaimed(offlineOp(1, 2, 3));
        assertThat(p.status()).isEqualTo(AssetOpStatus.REJECTED);
        assertThat(store.row(1).getReasonTipId()).isEqualTo(27000);

        ledgerRead = ledgerWith(1, 1_700_000_000_000L, 3, 0, 0, true, 11, 2);
        p = loop().processClaimed(offlineOp(2, 3, 4));
        assertThat(p.status()).isEqualTo(AssetOpStatus.APPLIED_PARTIAL);
    }

    @Test
    void 离线读到未见_旧纪元_没有行_读失败_损坏_都不终结() {
        reply(Delivery.answered(AssetOpResult.localNotHere()));
        // 未见
        ledgerRead = ledgerWith(1_700_000_000_000L, 1, 0, 0, false);
        assertThat(loop().processClaimed(offlineOp(1, 5, 3)).finalized()).isFalse();
        // 旧纪元（账本纪元更大：这一 seq 的结局不可采信）
        ledgerRead = ledgerWith(1_800_000_000_000L, 1, 0, 0, false);
        assertThat(loop().processClaimed(offlineOp(2, 1, 3)).finalized()).isFalse();
        assertThat(count("game.guild.assetop.ledger.read", "result", "unseen")).isEqualTo(2);
        // 没有 player_state 行
        ledgerRead = new Read.Absent();
        assertThat(loop().processClaimed(offlineOp(3, 1, 3)).finalized()).isFalse();
        assertThat(count("game.guild.assetop.ledger.read", "result", "absent")).isEqualTo(1);
        // 读失败、账本损坏
        ledgerRead = new Read.Failed("timeout", null);
        assertThat(loop().processClaimed(offlineOp(4, 1, 3)).finalized()).isFalse();
        ledgerRead = new Read.Loaded(PersistedAssetLedger.restore(AssetOpLedgerState.newBuilder()
                .addStreams(AssetOpStreamLedgerState.newBuilder().setStream(1).setStreamEpoch(1)).build()));
        assertThat(loop().processClaimed(offlineOp(5, 1, 3)).finalized()).isFalse();
        assertThat(count("game.guild.assetop.ledger.read", "result", "error")).isEqualTo(2);
        assertThat(count("game.guild.assetop.store.errors", "op", "ledger_read")).isEqualTo(2);
        // 都按 RETRY 退避（本地 NOT_HERE 是答复：覆盖答复列）
        assertThat(store.row(1).getLastOutcome()).isEqualTo(AssetOutcome.ASSET_OUTCOME_NOT_HERE_VALUE);
    }

    // ================================================================ 领取 / Tick

    @Test
    void 毒行跳过_计poison与decode() {
        store.insert(InMemoryAssetStore.pending(1, 11, 1, GOLD).setPayload(ByteString.copyFromUtf8("ÿÿ garbage"))
                .build());
        assertThat(loop().claim(new OpKey(1, 11))).isEmpty();
        assertThat(store.row(1).getNextAttemptMs()).isEqualTo(NOW + Duration.ofHours(1).toMillis());
        assertThat(count("game.guild.assetop.claim", "result", "poison")).isEqualTo(1);
        assertThat(count("game.guild.assetop.store.errors", "op", "decode")).isEqualTo(1);
    }

    @Test
    void 领取后被人工终结抢先_不下发() {
        store.insert(InMemoryAssetStore.pending(1, 11, 1, GOLD).build());
        store.afterClaimCas = id -> store.rows.put(id, store.row(id).toBuilder()
                .setStatus(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_ABORTED).build());
        assertThat(loop().claim(new OpKey(1, 11))).isEmpty();
        assertThat(count("game.guild.assetop.claim", "result", "lost")).isEqualTo(1);
    }

    @Test
    void Tick并发不超过workers_每行恰好处理一次() throws Exception {
        ledgerRead = ledgerWith(1_700_000_000_000L, 1, 0, 0, false);
        for (long id = 1; id <= 20; id++) {
            store.insert(InMemoryAssetStore.pending(id, 100 + id, 1, GOLD).build());
            ledgersByPlayer.put(100 + id, ledgerWith(1, 1_700_000_000_000L, 1, 0, 0, false, 100 + id, id));
        }
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        ExecutorService scene = Executors.newCachedThreadPool();
        deliveries.add(() -> CompletableFuture.supplyAsync(() -> {
            int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            inFlight.decrementAndGet();
            return Delivery.answered(new AssetOpResult(AssetOutcome.ASSET_OUTCOME_APPLIED, 0, true, false, false));
        }, scene));
        AssetOpLoop loop = loop(3, Runnable::run);
        loop.start();
        try {
            assertThat(loop.tick()).isEqualTo(20);
        } finally {
            loop.stop(Duration.ofSeconds(5));
            scene.shutdownNow();
        }
        assertThat(maxInFlight.get()).isLessThanOrEqualTo(3);
        assertThat(store.finalized).hasSize(20);
        assertThat(store.finalized).extracting(GuildAssetStore.FinalizedOp::origin).containsOnly(DeliveryOrigin.LOOP);
        assertThat(store.rows.values()).allMatch(r -> r.getStatus() == GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_APPLIED);
    }

    @Test
    void 停止后Tick不再领行() {
        store.insert(InMemoryAssetStore.pending(1, 11, 1, GOLD).build());
        AssetOpLoop loop = loop();
        assertThat(loop.tick()).as("没启动").isZero();
        loop.start();
        loop.stop(Duration.ofSeconds(1));
        assertThat(loop.tick()).isZero();
        assertThat(store.row(1).getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING);
    }

    // ================================================================ 同步路径

    @Test
    void 同步路径_投递跑满预算后落库仍有自己的预算_终结带SYNC() throws Exception {
        ledgerRead = ledgerWith(1_700_000_000_000L, 1, 0, 0, false);
        store.insert(InMemoryAssetStore.pending(1, 11, 1, GOLD).setLeaseToken(99).setLeaseUntilMs(NOW + 10_000).build());
        AssetOp op = new AssetOp(1, 11, 1, 1, 1_700_000_000_000L, 1, 24, GOLD, 0, NOW + 600_000, 99, 0);
        ExecutorService scene = Executors.newSingleThreadExecutor();
        deliveries.add(() -> CompletableFuture.supplyAsync(() -> {
            try {
                Thread.sleep(150); // 比给的预算（100 ms）还长
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Delivery.answered(new AssetOpResult(AssetOutcome.ASSET_OUTCOME_APPLIED, 0, true, false, false));
        }, scene));
        ExecutorService settle = Executors.newSingleThreadExecutor();
        try {
            Processed p = loop(4, settle).processOne(op, DeliveryOrigin.SYNC, 100).get(5, TimeUnit.SECONDS);
            assertThat(p.finalized()).isTrue();
            assertThat(budgets.getFirst()).isLessThanOrEqualTo(100L);
            assertThat(store.finalized).extracting(GuildAssetStore.FinalizedOp::origin).containsExactly(DeliveryOrigin.SYNC);
        } finally {
            scene.shutdownNow();
            settle.shutdownNow();
        }
    }

    @Test
    void 同步路径_落库执行器满了不落库_计settle_rejected() throws Exception {
        store.insert(InMemoryAssetStore.pending(1, 11, 1, GOLD).setLeaseToken(99).build());
        AssetOp op = new AssetOp(1, 11, 1, 1, 1_700_000_000_000L, 1, 24, GOLD, 0, NOW + 600_000, 99, 0);
        reply(AssetOutcome.ASSET_OUTCOME_APPLIED, true, 0);
        Processed p = loop(4, task -> {
            throw new RejectedExecutionException("full");
        }).processOne(op, DeliveryOrigin.SYNC, 1_000).get(5, TimeUnit.SECONDS);
        assertThat(p.finalized()).isFalse();
        assertThat(store.row(1).getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING);
        assertThat(count("game.guild.assetop.store.errors", "op", "settle_rejected")).isEqualTo(1);
    }

    @Test
    void 同步路径_落库在执行器里排队太久_开工时已过最晚点就不落库_计settle_late_留给循环() throws Exception {
        store.insert(InMemoryAssetStore.pending(1, 11, 1, GOLD).setLeaseToken(99).setLeaseUntilMs(NOW + 10_000).build());
        AssetOp op = new AssetOp(1, 11, 1, 1, 1_700_000_000_000L, 1, 24, GOLD, 0, NOW + 600_000, 99, 0);
        reply(AssetOutcome.ASSET_OUTCOME_APPLIED, true, 0);
        // 落库执行器排队：任务晚于「投递预算 + 300 ms」才开工
        long lateMs = 50 + AssetOpLoop.SYNC_SETTLE_START_SLACK_MS + 200;
        java.util.concurrent.Executor slowQueue = task -> CompletableFuture.delayedExecutor(lateMs, TimeUnit.MILLISECONDS)
                .execute(task);
        Processed p = loop(4, slowQueue).processOne(op, DeliveryOrigin.SYNC, 50).get(5, TimeUnit.SECONDS);
        assertThat(p.finalized()).isFalse();
        assertThat(store.row(1).getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING);
        assertThat(store.finalized).isEmpty();
        assertThat(count("game.guild.assetop.store.errors", "op", "settle_late")).isEqualTo(1);
    }

    // ================================================================ 未决行按类

    private double pending(String reading, String stream, PendingClass pendingClass) {
        return meters.get("game.guild.assetop.pending." + reading).tag("stream", stream).tag("class", pendingClass.label()).gauge().value();
    }

    @Test
    void 未决行按流与类别刷新_清空的那一类归零() {
        store.pendingGroups = List.of(new PendingGroup(1, PendingClass.ONLINE_RETRY, 2, NOW - 90_000),
                new PendingGroup(2, PendingClass.OFFLINE, 5, NOW + 1_000));
        AssetOpLoop loop = loop();
        loop.refreshPendingAge();
        assertThat(pending("rows", "guild_debit", PendingClass.ONLINE_RETRY)).isEqualTo(2);
        assertThat(pending("oldest.age.seconds", "guild_debit", PendingClass.ONLINE_RETRY)).isEqualTo(90);
        assertThat(pending("rows", "guild_debit", PendingClass.OFFLINE)).as("别的类不受影响").isZero();
        assertThat(pending("rows", "guild_credit", PendingClass.OFFLINE)).isEqualTo(5);
        assertThat(pending("oldest.age.seconds", "guild_credit", PendingClass.OFFLINE)).as("建行时刻晚于本机的钟按 0").isZero();

        store.pendingGroups = List.of();
        loop.refreshPendingAge();
        assertThat(pending("rows", "guild_debit", PendingClass.ONLINE_RETRY)).isZero();
        assertThat(pending("oldest.age.seconds", "guild_debit", PendingClass.ONLINE_RETRY)).isZero();
    }

    @Test
    void 读失败时读数留着上次的值_也不算刷新过() {
        AssetOpLoop loop = loop().withPendingAgeFreshness(GaugeFreshness.expect(meters, "guild.assetop_pending_age", Duration.ofMinutes(5)));
        store.pendingGroups = null;
        loop.refreshPendingAge();
        assertThat(meters.get("game.gauge.refresh.last.success.epoch_seconds").gauge().value()).isZero();
        store.pendingGroups = List.of(new PendingGroup(1, PendingClass.ALERT, 3, NOW - 1_000));
        loop.refreshPendingAge();
        assertThat(meters.get("game.gauge.refresh.last.success.epoch_seconds").gauge().value()).isPositive();
        store.pendingGroups = null;
        loop.refreshPendingAge();
        assertThat(pending("rows", "guild_debit", PendingClass.ALERT)).isEqualTo(3);
    }

    @Test
    void 循环参数校验同基线() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new AssetOpLoop.Config(Duration.ofSeconds(2), 4, 8,
                Duration.ofSeconds(10), Duration.ofMillis(2500), BASE_MS, MAX_BACKOFF, Duration.ofHours(1), 3, 5, OFFLINE_BACKOFF))
                .hasMessageContaining("batch");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new AssetOpLoop.Config(Duration.ofSeconds(2), 100, 8,
                Duration.ofSeconds(4), Duration.ofMillis(2500), BASE_MS, MAX_BACKOFF, Duration.ofHours(1), 3, 5, OFFLINE_BACKOFF))
                .hasMessageContaining("lease");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new AssetOpLoop.Config(Duration.ofSeconds(2), 100, 8,
                Duration.ofSeconds(10), Duration.ofMillis(700), BASE_MS, MAX_BACKOFF, Duration.ofHours(1), 3, 5, OFFLINE_BACKOFF))
                .hasMessageContaining("op-budget");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new AssetOpLoop.Config(Duration.ofSeconds(2), 100, 8,
                Duration.ofSeconds(10), Duration.ofMillis(2500), 0, MAX_BACKOFF, Duration.ofHours(1), 3, 5, OFFLINE_BACKOFF))
                .hasMessageContaining("退避");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new AssetOpLoop.Config(Duration.ofSeconds(2), 100, 8,
                Duration.ofSeconds(10), Duration.ofMillis(2500), BASE_MS, MAX_BACKOFF, Duration.ofHours(1), 3, 5,
                MAX_BACKOFF.minusMillis(1))).hasMessageContaining("offline parking");
    }
}
