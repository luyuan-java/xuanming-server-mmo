package com.game.trade.commerce;

import static com.game.trade.commerce.CommerceRules.*;

import com.game.api.asset.AssetOpSignatures;
import com.game.api.asset.AssetRpc;
import com.game.api.proto.AssetOutcome;
import com.game.common.deadline.Deadline;
import com.game.common.release.ReleaseTrack;
import com.game.common.workshard.WorkShard;
import com.game.discovery.asset.AssetOpWakeSubscriber;
import com.game.discovery.asset.ReliableAssetDelivery;
import com.game.player.store.asset.AssetSeqState;
import com.game.player.store.asset.PersistedAssetLedgerReader;
import com.game.trade.store.pb.TradeAssetOpRow;
import com.game.trade.store.pb.TradeCommerceRow;
import com.google.protobuf.InvalidProtocolBufferException;
import java.sql.SQLException;
import java.util.concurrent.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 合同、商城与人民币寄售的恢复循环，一条线程、一秒一拍、整轮 10 秒；资产指令的投递在 {@link TradeAssetOpLoop} 自己的线程上。
 * 关闭时先等各循环停下，再由 Spring 关 RPC 客户端、计时器与数据源。
 */
public final class CommerceRuntime implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(CommerceRuntime.class);
    /** 2026-10-22 评审修正（L947）：单行推进预算必须从整轮截止推出并预留推迟与 ACK 余量。 */
    static final long RESERVE_ACK_MS = 500L;
    static final long RESERVE_DEFER_MS = 300L;
    static final long MIN_STEP_BUDGET_MS = 200L;
    static final long MAX_STEP_BUDGET_MS = 5_000L;

    /** 按整轮剩余预算计算单行合同推进子预算（预留 ACK 500ms + 推迟 300ms、取剩余一半、上限 5s、不足 200ms 不开新行）。 */
    static long stepBudgetMs(long remainingMillis) {
        long available = remainingMillis - RESERVE_ACK_MS - RESERVE_DEFER_MS;
        if (available < MIN_STEP_BUDGET_MS) {
            return 0L;
        }
        return Math.min(MAX_STEP_BUDGET_MS, Math.max(MIN_STEP_BUDGET_MS, available / 2L));
    }

    /** 合同推进失败的类别，取值见 {@link CommerceEvents#CONTRACT_FAILURES}。conflict 只指锁内发现预读的东西已经变了，立即重试即可。 */
    static String classifyContractFailure(TradeCommerceRow row, Throwable failure) {
        if (failure instanceof CommerceEngine.OwnerChangedContract) {
            return row.getKind() == 6 ? "role_conflict" : "owner_changed"; // 寄售牵着商城的订单，不能自己隔离，隔几分钟再看
        }
        if (failure instanceof CommerceEngine.CorruptContract) {
            return "corrupt";
        }
        if (failure instanceof CommerceStore.PendingBackpressure) {
            return "too_many_pending";
        }
        if (failure instanceof CommerceRules.Refusal ref && ref.tip() == CommerceRules.CONFLICT) {
            return "role_conflict";
        }
        if (failure instanceof java.util.ConcurrentModificationException) {
            return "conflict";
        }
        return "retry";
    }
    private final CommerceEngine e;
    private final CommerceMatching matching;
    private final ReliableAssetDelivery delivery;
    private final PersistedAssetLedgerReader ledger;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon(true).name("trade-commerce-recovery").factory());
    private final AtomicBoolean started = new AtomicBoolean();
    private final OfficialMallClient mall;
    private final RmbConsignmentService rmb;
    private final TradeAssetOpLoop assetOps;
    private volatile AssetOpWakeSubscriber wake;
    private volatile CommerceEvents events = CommerceEvents.NONE;
    private volatile WorkShard.Membership shardMembership;
    private volatile com.game.common.workshard.LoopLiveness liveness;
    // 仅由驱动 tick 的单个工作线程持有；尝试后前移、到表尾再绕回，不让离线玩家占满首页。
    private long ackAfterOpId;
    public CommerceRuntime(CommerceEngine e, ReliableAssetDelivery delivery, PersistedAssetLedgerReader ledger) {
        this(e, delivery, ledger, null);
    }
    public CommerceRuntime(
        CommerceEngine e, ReliableAssetDelivery delivery, PersistedAssetLedgerReader ledger, OfficialMallClient mall) {
        this(e, delivery, ledger, mall, null);
    }
    public CommerceRuntime(CommerceEngine e, ReliableAssetDelivery delivery, PersistedAssetLedgerReader ledger,
                           OfficialMallClient mall, RmbConsignmentService rmb) {
        this.e = e;
        this.matching = new CommerceMatching(e);
        this.delivery = delivery;
        this.ledger = ledger;
        this.mall = mall;
        this.rmb = rmb;
        this.assetOps = new TradeAssetOpLoop(e.store, delivery, ledger, e.clock);
    }

    /** 挂载 64 片 HRW 后台分工成员表（未挂载或成员表为空时本副本承担全部 64 片）。 */
    public CommerceRuntime withShardMembership(WorkShard.Membership membership) {
        this.shardMembership = membership;
        assetOps.withShardMembership(membership);
        return this;
    }

    CommerceRuntime withEvents(CommerceEvents sink) {
        this.events = sink;
        assetOps.withEvents(sink);
        return this;
    }

    /** 玩家落地唤醒的订阅端，随本循环一起启停；不接时未决指令只靠自己的退避。 */
    CommerceRuntime withWake(AssetOpWakeSubscriber subscriber) {
        this.wake = subscriber;
        return this;
    }

    TradeAssetOpLoop assetOps() {
        return assetOps;
    }

    /** 挂载后台循环活性探针与每轮 Throwable 兜底。 */
    public CommerceRuntime withLiveness(com.game.common.workshard.LoopLiveness liveness) {
        this.liveness = liveness;
        return this;
    }
    public void start() {
        if (!ReleaseTrack.fromEnv().runsGlobalBackgroundWork()) { // 金丝雀副本不做全服的后台工作
            close();
            return;
        }
        if (started.compareAndSet(false, true)) {
            worker.scheduleWithFixedDelay(this::runScheduledRound, 0, 1, TimeUnit.SECONDS);
            assetOps.start();
            if (wake != null)
                wake.start();
        }
    }

    void runScheduledRound() {
        var live = this.liveness;
        Runnable step = () -> {
            try {
                tick(Deadline.after(10000));
            } catch (Exception failure) {
                if (!Thread.currentThread().isInterrupted())
                    log.error("commerce recovery round failed", failure);
            }
        };
        if (live != null) {
            live.runGuarded(step);
        } else {
            try {
                step.run();
            } catch (Throwable failure) {
                log.error("commerce recovery round crashed, next round continues", failure);
            }
        }
    }
    /** 只由本工作线程或未启动 worker 的测试串行调用；ACK 游标不允许并发驱动。 */
    public void tick(Deadline budget) throws SQLException {
        if (rmb != null && budget.remainingMillis() > 500) {
            try { rmb.poll(Deadline.after(Math.min(2500, budget.remainingMillis()))); }
            catch (Exception unknown) {
                if (unknown instanceof InterruptedException) Thread.currentThread().interrupt();
                log.error("rmb consignment poll failed, cursor and contracts kept", unknown);
            }
        }
        if (mall != null && budget.remainingMillis() > 500)
            try {
                mall.tick(Deadline.after(Math.min(2500, budget.remainingMillis())));
            } catch (Exception unknown) {
                if (unknown instanceof InterruptedException)
                    Thread.currentThread().interrupt();
                log.error("mall delivery recovery failed, orders kept", unknown);
            }
        var membership = this.shardMembership;
        var dueRows = e.store.due(e.clock.getAsLong(), 100, membership == null ? WorkShard.allShardsColumnFilter("work_shard")
                : membership.shardColumnFilter("trade_commerce", "work_shard"));
        for (var row : dueRows) {
            long rowBudgetMs = stepBudgetMs(budget.remainingMillis());
            if (rowBudgetMs < MIN_STEP_BUDGET_MS) {
                events.tickTruncated();
                break;
            }
            try {
                step(row, Deadline.after(rowBudgetMs));
            } catch (SQLException | RuntimeException failure) {
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                // 即使单行子预算耗尽，只要整轮仍留有预留余量就必须执行分类/推迟，防止卡住的队头行反复饥饿后续合同与 ACK。
                long deferBudgetMs = Math.min(RESERVE_DEFER_MS, Math.max(100L, budget.remainingMillis()));
                deferContract(row, failure, Deadline.after(deferBudgetMs));
            }
        }
        var acks = e.store.ackDue(ackAfterOpId, 50, membership == null ? WorkShard.SqlFilter.ALL
                : membership.sqlFilter("trade_ack", "player_id"));
        for (var op : acks) {
            if (budget.remainingMillis() < 300)
                return;
            try {
                ack(op, budget);
            } catch (SQLException failure) {
                log.error("receipt release could not be saved, kept op_id={}", Long.toUnsignedString(op.getOpId()), failure);
            }
            ackAfterOpId = op.getOpId();
        }
        if (acks.size() < 50)
            ackAfterOpId = 0;
    }
    private void step(TradeCommerceRow row, Deadline budget) throws SQLException {
        if (row.getKind() == 6) {
            if (rmb == null) throw new SQLException("rmb consignment is not configured");
            try { rmb.advance(row, budget); }
            catch (SQLException | RuntimeException failure) { throw failure; }
            catch (Exception failure) {
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new SQLException("rmb consignment step failed, contract kept", failure);
            }
            return;
        }
        var w = CommerceEngine.workflow(row);
        if (w.getStage().equals("bid_ready")) {
            matching.acceptBid(row, budget);
            return;
        }
        if (w.getStage().equals("bid_held")) {
            settleHeldBid(row, budget);
            return;
        }
        TradeCommerceRow advanced = e.advance(row, budget);
        TradeCommerceRow candidate = advanced != null ? advanced : row;
        if (candidate.getKind() == 4 && candidate.getSide() != 0 && candidate.getOnOrderBook()) {
            try {
                if (matching.match(candidate, budget))
                    events.contractQuarantined();
            } catch (SQLException | RuntimeException failure) {
                rematchSoon(candidate, failure);
            }
        }
    }
    /** 撮合没成不是这张挂单的错，不推迟它，单独计数；推进刚把它排到一小时后，要拉回来下一拍再撮一次。 */
    private void rematchSoon(TradeCommerceRow taker, Exception failure) {
        if (Thread.currentThread().isInterrupted())
            return;
        String category = classifyContractFailure(taker, failure);
        events.matchFailed(category);
        if ("conflict".equals(category))
            log.info("order book changed while matching, retried next round commerce_id={}", Long.toUnsignedString(taker.getCommerceId()));
        else
            log.error("order matching failed, retried next round class={} commerce_id={}", category,
                Long.toUnsignedString(taker.getCommerceId()), failure);
        try {
            // 自己的一小段时间：这一行的预算可能就是撮合用完的
            e.store.wake(taker.getCommerceId(), e.clock.getAsLong(), Deadline.after(RESERVE_DEFER_MS));
        } catch (SQLException | RuntimeException wakeFailure) {
            log.warn("rematch wake failed commerce_id={}", Long.toUnsignedString(taker.getCommerceId()), wakeFailure);
        }
    }
    private void settleHeldBid(TradeCommerceRow row, Deadline budget) throws SQLException {
        var parent = e.store.get(row.getParentId());
        if (parent == null)
            throw new CommerceEngine.CorruptContract("持有竞价的拍品不存在");
        int parentStatus = parent.getStatus();
        if (parentStatus == CANCELLED) {
            var lw = CommerceEngine.workflow(parent);
            if (!heldBidKeepsFunds(lw, row.getCommerceId())) {
                throw new CommerceEngine.CorruptContract(
                        "拍品按撤单结案，卖家所得腿却发出过或赢家那份货到过，出价冻结款不能自动退回");
            }
        } else if (parentStatus != SETTLED) {
            long now = e.clock.getAsLong();
            e.store.defer(row, Math.min(Math.max(parent.getExpiresMs(), now + 30000), now + 3600000), budget);
            return;
        }
        e.store.transaction(budget, c -> {
            var current = e.store.lock(c, row.getCommerceId());
            if (current == null)
                return null;
            var w = CommerceEngine.workflow(current);
            if (!w.getStage().equals("bid_held"))
                return null;
            if (parentStatus == CANCELLED) {
                w.setStage("bid_refund");
                e.store.save(c, current.toBuilder().setStatus(CANCEL_PENDING)
                        .setWorkflowProto(w.build().toByteString()).setUpdatedMs(e.clock.getAsLong()));
                return null;
            }
            w.setStage("done");
            e.store.markConsumed(c, current.getCommerceId());
            e.store.save(c, current.toBuilder().setStatus(SETTLED)
                                .setWorkflowProto(w.build().toByteString()).setUpdatedMs(e.clock.getAsLong()));
            return null;
        });
    }
    private void deferContract(TradeCommerceRow row, Exception failure, Deadline budget) {
        String category = classifyContractFailure(row, failure);
        events.contractFailed(category);
        // 观察值并发变化（conflict）不推迟，留待下一轮立即重试。
        if ("conflict".equals(category)) {
            log.info("contract changed while advancing, retried next round class=conflict commerce_id={} version={}",
                    Long.toUnsignedString(row.getCommerceId()), row.getVersion());
            return;
        }
        if ("owner_changed".equals(category) || "corrupt".equals(category))
            try {
                boolean quarantined = "owner_changed".equals(category)
                        ? e.store.quarantine(row, CommerceRules.MANUAL_REASON_OWNER_CHANGED, failure.getMessage(),
                                e.clock.getAsLong(), budget)
                        : e.store.quarantine(row, budget);
                if (quarantined) {
                    events.contractQuarantined();
                    log.error("contract quarantined for manual handling class={} commerce_id={} version={}", category,
                        Long.toUnsignedString(row.getCommerceId()), row.getVersion(), failure);
                    return;
                }
            } catch (SQLException | RuntimeException quarantineFailure) {
                log.error("contract quarantine failed commerce_id={}", Long.toUnsignedString(row.getCommerceId()), quarantineFailure);
            }
        // 参与的角色正挂着寄售，或寄售的卖家换过主人（role_conflict）：重试没用，5 分钟再看，单独告警。
        long base = "role_conflict".equals(category) ? 300_000L
            : "too_many_pending".equals(category) ? 60_000L : 10_000L;
        long until = e.clock.getAsLong() + (long) (base * ThreadLocalRandom.current().nextDouble(0.8, 1.2));
        try {
            boolean deferred = e.store.defer(row, until, budget);
            if ("too_many_pending".equals(category))
                log.info("contract waits for the player's pending asset ops class={} commerce_id={} deferred={} until_ms={}", category,
                    Long.toUnsignedString(row.getCommerceId()), deferred, until);
            else if ("role_conflict".equals(category))
                log.warn("contract blocked by a party role class={} commerce_id={} deferred={} until_ms={}", category,
                    Long.toUnsignedString(row.getCommerceId()), deferred, until);
            else
                log.error("contract step failed class={} commerce_id={} deferred={} until_ms={}", category,
                    Long.toUnsignedString(row.getCommerceId()), deferred, until, failure);
        } catch (SQLException | RuntimeException deferFailure) {
            failure.addSuppressed(deferFailure);
            log.error("contract step failed and could not be deferred class={} commerce_id={}", category, Long.toUnsignedString(row.getCommerceId()), failure);
        }
    }

    private void ack(TradeAssetOpRow op, Deadline budget) throws SQLException {
        try {
            var req = TradeAssetOpLoop.request(op);
            var before = ledger.read(op.getPlayerId());
            if (before instanceof PersistedAssetLedgerReader.Read.Loaded loaded
                && loaded.ledger().classify(op.getStream(), op.getStreamEpoch(), op.getSeq()) == AssetSeqState.BEHIND_WINDOW
                && op.getStatus() == 2 && !op.getEscrowSnapshot().isEmpty()) {
                // 原业务已提交并持有完整快照；这里仅清理释放待办，不以滑出窗口证明任何新业务结局。
                e.store.ackDone(CommerceStore.OpKey.of(op), budget);
                return;
            }
            Deadline call = Deadline.after(Math.min(1500, budget.remainingMillis() - 50));
            var answer = call.await(delivery.deliver(AssetRpc.ACK_RECEIPT, req, call), "receipt release");
            if (!answer.answered()) {
                log.warn("receipt release got no answer, kept op_id={}", Long.toUnsignedString(op.getOpId()), answer.error());
                return;
            }
            if (answer.response().getOutcome() != AssetOutcome.ASSET_OUTCOME_APPLIED)
                return;
            var read = ledger.read(op.getPlayerId());
            if (read instanceof PersistedAssetLedgerReader.Read.Failed failed) {
                log.warn("receipt release could not be confirmed from the archive, kept op_id={}", Long.toUnsignedString(op.getOpId()), failed.cause());
                return;
            }
            if (!(read instanceof PersistedAssetLedgerReader.Read.Loaded loaded)
                || loaded.ledger().classify(op.getStream(), op.getStreamEpoch(), op.getSeq()) != AssetSeqState.APPLIED
                || !loaded.ledger().identityMatches(op.getStream(), op.getStreamEpoch(), op.getSeq(), op.getOpId(),
                    AssetOpSignatures.requestDigest(req))
                || !loaded.ledger().receipt(op.getStream(), op.getStreamEpoch(), op.getSeq()).getSnapshotProto().isEmpty())
                return;
            e.store.ackDone(CommerceStore.OpKey.of(op), budget);
        } catch (InvalidProtocolBufferException | RuntimeException unknown) {
            // 同一ACK待办保留并越过本行；下一轮绕回重试，坏载荷不能挡住其它玩家。
            log.warn("receipt release failed op_id={}", Long.toUnsignedString(op.getOpId()), unknown);
        }
    }
    @Override
    public void close() {
        var live = this.liveness;
        if (live != null) {
            live.close();
        }
        // 先不接新的唤醒：反过来的话，本副本还会抢走去重键，却什么也不处理
        if (wake != null)
            wake.stopAccepting();
        assetOps.close();
        if (wake != null)
            wake.close();
        worker.shutdownNow();
        try {
            if (!worker.awaitTermination(10, TimeUnit.SECONDS))
                throw new IllegalStateException("commerce recovery thread did not stop in time");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while closing commerce recovery", e);
        }
    }
}
