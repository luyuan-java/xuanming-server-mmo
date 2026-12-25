package com.game.trade.commerce;

import static com.game.trade.commerce.CommerceStore.*;

import com.game.api.asset.AssetOpSignatures;
import com.game.api.asset.AssetRpc;
import com.game.api.proto.AssetBundle;
import com.game.api.proto.AssetOpRequest;
import com.game.api.proto.AssetOpResponse;
import com.game.api.proto.AssetOutcome;
import com.game.common.deadline.Deadline;
import com.game.common.workshard.LoopLiveness;
import com.game.common.workshard.WorkShard;
import com.game.discovery.asset.PendingClass;
import com.game.discovery.asset.ReliableAssetDelivery;
import com.game.player.store.asset.AssetLedgerRules;
import com.game.player.store.asset.AssetSeqState;
import com.game.player.store.asset.PersistedAssetLedgerReader;
import com.game.trade.store.pb.TradeAssetOpRow;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 交易资产指令的投递与善后（Go {@code go/trade/internal/svc/assetchannel.go}、{@code go/shared/assetop}）。
 *
 * <p>一条指令的一生：合同推进时建行 → 到期或玩家落地时领取 → 投给玩家所在的 scene → 读玩家<b>已落盘的账本</b>证明结局 → 终结并唤醒合同。
 * 只有账本能终结一条指令；scene 的答复只决定要不要去读账本、没有结论时隔多久再来。
 *
 * <p>与合同推进（{@link CommerceRuntime}）分开跑：投递要等远端，一个连不上的 scene 不能让别人的合同跟着停。每个副本只做分给自己的片：
 * <ul>
 *   <li>重投：每秒一拍，至多 {@value #BATCH} 条，{@value #WORKERS} 条线程并行；玩家离线的停放到半小时一次；</li>
 *   <li>落地唤醒（{@link #wakePlayer}）：玩家进场完成就把他名下的全投一遍，停放中的不用等到点；</li>
 *   <li>自动放弃（{@link #abandonRound}）：180 天都没扣到、又证实 scene 从没见过的托管扣款。合同按没扣到处理，另一方的托管得以退回；</li>
 *   <li>终态清理（{@link #cleanupRound}）与未决指令的分类读数（{@link #refreshPending}）。</li>
 * </ul>
 */
final class TradeAssetOpLoop implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(TradeAssetOpLoop.class);

    static final int BATCH = 100;
    static final int WORKERS = 8;
    /** 落地唤醒同时处理几名玩家、每名至多多久。 */
    static final int WAKE_CONCURRENCY = 4;
    static final long WAKE_BUDGET_MS = 10_000;
    static final long LEASE_MS = 10_000;
    /** 单次 RPC 上限 800 毫秒，留得下换节点重投一次或等落盘的几次重查。 */
    private static final long DELIVER_MS = 1_800;
    private static final long STORE_MS = 700;
    /** 剩余时间不足一整行就不开新行。 */
    static final long ROW_MS = DELIVER_MS + STORE_MS;

    /** 没发出去的指令投到第几次才去读玩家存档：刚下线的人多半很快回来，不必每次都读一整份存档。 */
    static final int LEDGER_AFTER_ATTEMPTS = 3;
    static final int PARK_AFTER_ATTEMPTS = 5;
    static final long PARK_MS = TimeUnit.MINUTES.toMillis(30);
    /** scene 说已有结局、存档里还没有：头一次隔这么久再看，之后走普通退避。 */
    static final long FLUSH_WAIT_MS = 500;
    static final long MAX_BACKOFF_MS = 60_000;
    static final long POISON_DELAY_MS = TimeUnit.HOURS.toMillis(1);

    static final long ABANDON_AFTER_MS = TimeUnit.DAYS.toMillis(180);
    /** 距最后一次可能的发送至少这么久，才敢说没有在途的请求。 */
    static final long ABANDON_QUIET_MS = TimeUnit.HOURS.toMillis(1);
    static final int ABANDON_BATCH = 200;
    static final long CLEANUP_KEEP_MS = TimeUnit.DAYS.toMillis(30);
    static final int CLEANUP_BATCH = 500;
    static final int CLEANUP_BATCHES = 20;

    private final CommerceStore store;
    private final ReliableAssetDelivery delivery;
    private final PersistedAssetLedgerReader ledger;
    private final LongSupplier clock;
    private final ScheduledExecutorService recovery = scheduler("trade-asset-recovery");
    private final ScheduledExecutorService maintenance = scheduler("trade-asset-maintenance");
    private final ExecutorService workers = Executors.newFixedThreadPool(WORKERS,
        Thread.ofPlatform().daemon(true).name("trade-asset-worker-", 0).factory());
    private final LoopLiveness recoveryLiveness = new LoopLiveness("trade", "asset_recovery");
    private final LoopLiveness maintenanceLiveness = new LoopLiveness("trade", "asset_maintenance");
    private volatile WorkShard.Membership membership;
    private volatile CommerceEvents events = CommerceEvents.NONE;
    private volatile boolean closing;
    /** 只由维护线程读写：一批没看完，下一轮从这里接着看，不让看过又不能放弃的老行一直占着前排。 */
    private long abandonAfterOpId;

    TradeAssetOpLoop(CommerceStore store, ReliableAssetDelivery delivery, PersistedAssetLedgerReader ledger, LongSupplier clock) {
        this.store = store;
        this.delivery = delivery;
        this.ledger = ledger;
        this.clock = clock;
    }

    private static ScheduledExecutorService scheduler(String name) {
        return Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon(true).name(name).factory());
    }

    void withShardMembership(WorkShard.Membership shards) {
        membership = shards;
    }

    void withEvents(CommerceEvents sink) {
        events = sink;
    }

    /** 两条线程的活性，由装配方绑定指标。 */
    List<LoopLiveness> liveness() {
        return List.of(recoveryLiveness, maintenanceLiveness);
    }

    void start() {
        recovery.scheduleWithFixedDelay(guarded(recoveryLiveness, "list", this::tick), 0, 1_000, TimeUnit.MILLISECONDS);
        maintenance.scheduleWithFixedDelay(guarded(maintenanceLiveness, "pending_age", this::refreshPending), 0, 30_000,
            TimeUnit.MILLISECONDS);
        repeat("abandon", this::abandonRound, TimeUnit.HOURS.toMillis(1));
        repeat("cleanup", this::cleanupRound, TimeUnit.MINUTES.toMillis(10));
    }

    /** 首轮随机错开，几个副本一起重启时不会同时扫库。 */
    private void repeat(String what, Round round, long intervalMs) {
        maintenance.scheduleWithFixedDelay(guarded(maintenanceLiveness, what, round),
            ThreadLocalRandom.current().nextLong(intervalMs), intervalMs, TimeUnit.MILLISECONDS);
    }

    @FunctionalInterface
    private interface Round {
        void run() throws SQLException, InterruptedException;
    }

    private Runnable guarded(LoopLiveness liveness, String what, Round round) {
        return () -> liveness.runGuarded(() -> {
            try {
                round.run();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (SQLException failure) {
                if (!closing) {
                    events.opStoreError(what);
                    log.error("[TradeAssetOp] background round failed round={}", what, failure);
                }
            }
        });
    }

    private WorkShard.SqlFilter owned() {
        var shards = membership;
        return shards == null ? WorkShard.SqlFilter.ALL : shards.sqlFilter("trade_op", "player_id");
    }

    // ================================================================ 重投

    /** 一拍：取到期的指令并行投递，全部做完才回。单条失败只影响它自己。 */
    void tick() throws SQLException, InterruptedException {
        List<Callable<Boolean>> rows = new ArrayList<>();
        for (OpKey key : store.pendingOps(clock.getAsLong(), BATCH, owned())) rows.add(() -> claimAndProcess(key));
        workers.invokeAll(rows);
    }

    /**
     * 玩家刚进场完成：把他名下的未决指令立刻各投一遍，回处理了几条。没轮到的照常等自己的下次时刻。
     *
     * @param budget 只决定要不要开始下一条，已开始的不会被截断
     */
    int wakePlayer(long player, Deadline budget) throws SQLException {
        int processed = 0;
        for (OpKey key : store.pendingOpsOf(player, 2 * AssetLedgerRules.MAX_PENDING)) {
            if (budget.remainingMillis() < ROW_MS)
                break;
            if (claimAndProcess(key))
                processed++;
        }
        return processed;
    }

    /** 没领到（别人在做、已终结、正在停服）回 false。出错就放着：租约到期后会再被取到。 */
    private boolean claimAndProcess(OpKey key) {
        if (closing)
            return false;
        TradeAssetOpRow op = null;
        try {
            op = claim(key);
            if (op != null)
                process(op);
        } catch (SQLException | RuntimeException failure) {
            events.opStoreError(op == null ? "claim" : "settle");
            log.error("[TradeAssetOp] row failed, retried after its lease expires op_id={} player_id={}",
                Long.toUnsignedString(key.opId()), Long.toUnsignedString(key.playerId()), failure);
        }
        return op != null;
    }

    private TradeAssetOpRow claim(OpKey key) throws SQLException {
        long now = clock.getAsLong();
        return store.claimOp(key, now, now + LEASE_MS, ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE),
            Deadline.after(STORE_MS));
    }

    private void process(TradeAssetOpRow op) throws SQLException {
        AssetRpc rpc = rpcOf(op);
        AssetOpRequest request = requestOrNull(op);
        if (rpc == null || request == null) {
            events.opPoisoned();
            log.error("[TradeAssetOp] malformed row, not sent, needs manual repair op_id={} player_id={} stream={}",
                Long.toUnsignedString(op.getOpId()), Long.toUnsignedString(op.getPlayerId()), op.getStream());
            // 缺省答复 = 结局不明：归到「要人看」一类，不当成还在正常重投
            reschedule(op, POISON_DELAY_MS, false, AssetOpResponse.getDefaultInstance());
            return;
        }
        var result = deliver(rpc, request);
        AssetOpResponse answer = result.answered() ? result.response() : null;
        boolean decided = answer != null && isDecision(answer.getOutcome());
        Proof proof = decided || result.local() && op.getAttempts() >= LEDGER_AFTER_ATTEMPTS
            ? proof(op, request, ledger.read(op.getPlayerId())) : null;
        if (result.error() instanceof ReliableAssetDelivery.OutcomeFlipException
            || decided && proof != null && proof.applied() != (answer.getOutcome() == AssetOutcome.ASSET_OUTCOME_APPLIED)) {
            events.opOutcomeFlip(op.getStream());
            log.error("[TradeAssetOp] conflicting outcomes for one op, needs manual check op_id={} player_id={} stream={} seq={}",
                Long.toUnsignedString(op.getOpId()), Long.toUnsignedString(op.getPlayerId()), op.getStream(),
                Long.toUnsignedString(op.getSeq()));
            reschedule(op, MAX_BACKOFF_MS, true, answer);
        } else if (proof != null) {
            finish(op, rpc, proof, answer != null && answer.getPartial());
        } else {
            reschedule(op, retryDelayMs(op, result), !result.local(), answer);
        }
    }

    /** 没有结论时隔多久再来。 */
    private long retryDelayMs(TradeAssetOpRow op, ReliableAssetDelivery.Delivery result) {
        long backoff = jitter(Math.min(MAX_BACKOFF_MS, 1_000L << Math.min(op.getAttempts(), 6)));
        if (!result.answered()) {
            log.warn("[TradeAssetOp] delivery failed op_id={} attempts={}: {}", Long.toUnsignedString(op.getOpId()), op.getAttempts(),
                String.valueOf(result.error()));
            return backoff;
        }
        return switch (result.response().getOutcome()) {
            case ASSET_OUTCOME_APPLIED, ASSET_OUTCOME_REJECTED ->
                isDecision(AssetOutcome.forNumber(op.getLastOutcome())) ? backoff : FLUSH_WAIT_MS;
            // 只有确实不在线才停放：换节点、重连租约里的玩家马上会回来
            case ASSET_OUTCOME_RETRY, ASSET_OUTCOME_NOT_HERE ->
                result.absent() && op.getAttempts() >= PARK_AFTER_ATTEMPTS ? jitter(PARK_MS) : backoff;
            default -> {
                events.opUnknown(op.getStream());
                log.error("[TradeAssetOp] scene returned an unknown outcome, needs manual check op_id={} player_id={} stream={} seq={} reason={}",
                    Long.toUnsignedString(op.getOpId()), Long.toUnsignedString(op.getPlayerId()), op.getStream(),
                    Long.toUnsignedString(op.getSeq()), result.response().getReason());
                yield MAX_BACKOFF_MS;
            }
        };
    }

    private static boolean isDecision(AssetOutcome outcome) {
        return outcome == AssetOutcome.ASSET_OUTCOME_APPLIED || outcome == AssetOutcome.ASSET_OUTCOME_REJECTED;
    }

    private static long jitter(long delayMs) {
        return (long) (delayMs * ThreadLocalRandom.current().nextDouble(0.8, 1.2));
    }

    private void reschedule(TradeAssetOpRow op, long delayMs, boolean sent, AssetOpResponse answer) throws SQLException {
        long now = clock.getAsLong();
        store.rescheduleOp(op, now + delayMs, now, sent, answer, Deadline.after(STORE_MS));
    }

    /** 过了截止改发中止，否则按流的方向；流号不认识回 null，绝不猜方向。 */
    private AssetRpc rpcOf(TradeAssetOpRow op) {
        return switch (op.getStream()) {
            case 3 -> op.getDeadlineMs() != 0 && op.getDeadlineMs() <= clock.getAsLong() ? AssetRpc.ABORT_DEBIT : AssetRpc.DEBIT;
            case 4 -> AssetRpc.CREDIT;
            default -> null;
        };
    }

    static AssetOpRequest request(TradeAssetOpRow op) throws InvalidProtocolBufferException {
        return AssetOpRequest.newBuilder()
            .setPlayerId(op.getPlayerId())
            .setStreamValue(op.getStream())
            .setStreamEpoch(op.getStreamEpoch())
            .setSeq(op.getSeq())
            .setCorrelationId(op.getOpId())
            .setTxType(op.getTxType())
            .setBundle(AssetBundle.parseFrom(op.getPayload()))
            .build();
    }

    /** 扣走的是具体一件装备、一只宝宝：没有原件就没法转交给买家。 */
    static boolean needsOriginal(AssetOpRequest request) {
        return request.getStreamValue() == 3 && (request.getBundle().getItemUuidsCount() > 0 || request.getBundle().getPetId() != 0);
    }

    private static AssetOpRequest requestOrNull(TradeAssetOpRow op) {
        try {
            return op.getPayload().isEmpty() ? null : request(op);
        } catch (InvalidProtocolBufferException malformed) {
            return null;
        }
    }

    private ReliableAssetDelivery.Delivery deliver(AssetRpc rpc, AssetOpRequest request) {
        Deadline deadline = Deadline.after(DELIVER_MS);
        try {
            return deadline.await(delivery.deliver(rpc, request, deadline), "trade asset delivery");
        } catch (RuntimeException unknown) {
            return ReliableAssetDelivery.Delivery.failed(unknown);
        }
    }

    // ================================================================ 终结

    /** 玩家已落盘账本给出的结局。 */
    private record Proof(boolean applied, boolean partial, int reason, ByteString snapshot) {
    }

    /** 账本里有结论、编号与请求摘要也都对得上，才算这条指令的证据；否则回 null，照常再等。 */
    private Proof proof(TradeAssetOpRow op, AssetOpRequest request, PersistedAssetLedgerReader.Read read) {
        if (read instanceof PersistedAssetLedgerReader.Read.Failed failed) {
            events.opStoreError("ledger");
            log.warn("[TradeAssetOp] ledger read failed, row kept op_id={} reason={}", Long.toUnsignedString(op.getOpId()),
                failed.reason(), failed.cause());
        }
        if (!(read instanceof PersistedAssetLedgerReader.Read.Loaded loaded))
            return null;
        var persisted = loaded.ledger();
        int stream = op.getStream();
        long epoch = op.getStreamEpoch();
        long seq = op.getSeq();
        var outcome = persisted.outcomeOf(stream, epoch, seq);
        if (!outcome.conclusive()
            || !persisted.identityMatches(stream, epoch, seq, op.getOpId(), AssetOpSignatures.requestDigest(request)))
            return null;
        boolean applied = outcome.state() == AssetSeqState.APPLIED;
        ByteString snapshot = persisted.receipt(stream, epoch, seq).getSnapshotProto();
        if (applied && snapshot.isEmpty() && needsOriginal(request))
            return null;
        return new Proof(applied, outcome.partial(), outcome.rejectionReason(), snapshot);
    }

    private void finish(TradeAssetOpRow op, AssetRpc rpc, Proof proof, boolean answeredPartial) throws SQLException {
        boolean partial = proof.applied() && (proof.partial() || answeredPartial || op.getLastReason() == REASON_PARTIAL);
        int status = partial ? OP_PARTIAL
            : proof.applied() ? OP_APPLIED
            : rpc == AssetRpc.ABORT_DEBIT && proof.reason() == 0 ? OP_ABORTED : OP_REJECTED;
        var outcome = proof.applied() ? AssetOutcome.ASSET_OUTCOME_APPLIED : AssetOutcome.ASSET_OUTCOME_REJECTED;
        if (!store.finalizeOp(op, status, outcome.getNumber(), partial ? REASON_PARTIAL : proof.reason(), proof.snapshot(),
                clock.getAsLong(), Deadline.after(STORE_MS)))
            return;
        if (partial) {
            events.opPartial(op.getStream());
            log.error("[TradeAssetOp] only partially applied, contract goes to manual op_id={} player_id={} ref_id={}",
                Long.toUnsignedString(op.getOpId()), Long.toUnsignedString(op.getPlayerId()), Long.toUnsignedString(op.getRefId()));
        }
        wakeContract(op);
    }

    /** 终结提交之后另起一笔唤醒合同：在指令行的锁里去锁合同行，会和推进的加锁次序相反。唤不醒也只是晚半分钟。 */
    private void wakeContract(TradeAssetOpRow op) {
        if (op.getRefKind() != 2)
            return;
        try {
            store.wake(op.getRefId(), clock.getAsLong(), Deadline.after(STORE_MS));
        } catch (SQLException | RuntimeException failure) {
            log.warn("[TradeAssetOp] contract wake failed, it is rechecked within 30s commerce_id={} op_id={}",
                Long.toUnsignedString(op.getRefId()), Long.toUnsignedString(op.getOpId()), failure);
        }
    }

    // ================================================================ 自动放弃

    void abandonRound() throws SQLException {
        var keys = store.abandonCandidates(clock.getAsLong() - ABANDON_AFTER_MS, abandonAfterOpId, ABANDON_BATCH, owned());
        for (OpKey key : keys) {
            if (closing)
                return;
            String skipped;
            try {
                skipped = abandon(key);
            } catch (SQLException | RuntimeException failure) {
                skipped = "store_error";
                log.error("[TradeAssetOp] abandon failed op_id={}", Long.toUnsignedString(key.opId()), failure);
            }
            if (skipped != null)
                events.opAbandonSkipped(skipped);
            abandonAfterOpId = key.opId();
        }
        if (keys.size() < ABANDON_BATCH)
            abandonAfterOpId = 0;
    }

    /** 证据齐全就放弃并回 null，否则回没放弃的原因、把租约还回去。 */
    private String abandon(OpKey key) throws SQLException {
        var op = claim(key);
        if (op == null)
            return "lease_lost";
        var owned = ledger.readWithOwner(op.getPlayerId());
        String keep = keepReason(op, owned);
        if (keep == null) {
            if (!store.abandonOp(op, clock.getAsLong(), Deadline.after(STORE_MS)))
                return "lease_lost";
            events.opAbandoned(op.getStream());
            log.warn("[TradeAssetOp] abandoned a debit the scene never saw op_id={} player_id={} ref_id={} created_ms={}",
                Long.toUnsignedString(op.getOpId()), Long.toUnsignedString(op.getPlayerId()), Long.toUnsignedString(op.getRefId()),
                op.getCreatedMs());
            wakeContract(op);
            return null;
        }
        AssetRpc rpc = rpcOf(op);
        AssetOpRequest request = requestOrNull(op);
        Proof proof = keep.equals("ledger_seen") && request != null ? proof(op, request, owned.ledger()) : null;
        if (proof != null)
            finish(op, rpc, proof, false);
        else
            store.releaseOp(op, clock.getAsLong(), Deadline.after(STORE_MS));
        return keep;
    }

    /** 放弃要的证据：没有节点拿着他的存档、没有在途的请求、已落盘的账本里从没见过这个序号。都齐了回 null，缺哪条回哪条。 */
    private String keepReason(TradeAssetOpRow op, PersistedAssetLedgerReader.Owned owned) {
        if (op.getLastSendMs() == 0)
            return "not_candidate";
        switch (owned.ownership()) {
            case HELD:
                return "located";
            case MISSING:
                return "ledger_unknown";
            case UNKNOWN:
                return "ledger_error";
            case RELEASED:
                break;
        }
        if (clock.getAsLong() - op.getLastSendMs() < ABANDON_QUIET_MS)
            return "recent";
        if (owned.ledger() instanceof PersistedAssetLedgerReader.Read.Failed)
            return "ledger_error";
        if (!(owned.ledger() instanceof PersistedAssetLedgerReader.Read.Loaded loaded))
            return "ledger_unknown";
        return switch (loaded.ledger().classify(op.getStream(), op.getStreamEpoch(), op.getSeq())) {
            case UNSEEN, AHEAD_OF_WINDOW -> null;
            case APPLIED, REJECTED -> "ledger_seen";
            default -> "ledger_unknown";
        };
    }

    // ================================================================ 清理与未决读数

    void cleanupRound() throws SQLException, InterruptedException {
        long before = clock.getAsLong() - CLEANUP_KEEP_MS;
        for (int batch = 0; batch < CLEANUP_BATCHES && !closing; batch++) {
            var keys = store.terminalOps(before, CLEANUP_BATCH, owned());
            int deleted = 0;
            for (OpKey key : keys) {
                if (closing)
                    return;
                try {
                    if (store.deleteTerminalOp(key, before, Deadline.after(2_000)))
                        deleted++;
                } catch (SQLException | RuntimeException failure) {
                    events.opStoreError("cleanup");
                    log.warn("[TradeAssetOp] cleanup failed for one row op_id={}", Long.toUnsignedString(key.opId()), failure);
                }
            }
            events.opsCleaned(deleted);
            // 一条都没删掉就别再读同一批
            if (keys.size() < CLEANUP_BATCH || deleted == 0)
                return;
            Thread.sleep(100);
        }
    }

    void refreshPending() throws SQLException {
        var groups = store.pendingByClass();
        long now = clock.getAsLong();
        for (int stream : new int[] {3, 4}) {
            for (var pendingClass : PendingClass.values()) {
                // 没回的组合就是 0 行：清空了的那一类不能停在旧值上
                var group = groups.stream().filter(g -> g.stream() == stream && g.pendingClass() == pendingClass).findFirst()
                    .orElse(new PendingGroup(stream, pendingClass, 0, now));
                events.pendingOps(stream, pendingClass, group.rows(), Math.max(0, now - group.oldestCreatedMs()) / 1000);
            }
        }
    }

    /** 不再领新行，等手上的做完；唤醒那一路由调用方先停。 */
    @Override
    public void close() {
        closing = true;
        liveness().forEach(LoopLiveness::close);
        recovery.shutdown();
        maintenance.shutdownNow();
        try {
            if (!recovery.awaitTermination(10, TimeUnit.SECONDS))
                recovery.shutdownNow();
            maintenance.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException stopped) {
            recovery.shutdownNow();
            Thread.currentThread().interrupt();
        }
        workers.shutdownNow();
    }
}
