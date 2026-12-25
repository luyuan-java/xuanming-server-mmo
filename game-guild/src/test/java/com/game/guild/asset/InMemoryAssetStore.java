package com.game.guild.asset;

import com.game.api.proto.AssetBundle;
import com.game.common.deadline.Deadline;
import com.game.common.workshard.WorkShard;
import com.game.guild.store.pb.GuildAssetOpKind;
import com.game.guild.store.pb.GuildAssetOpRow;
import com.game.guild.store.pb.GuildAssetOpStatus;
import com.google.protobuf.InvalidProtocolBufferException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * 单测用的资产账本 Store：内存里一张 {@code guild_asset_op}，语义照 {@link JdbcGuildAssetStore} 的接口契约（领取 CAS、令牌重排、
 * {@code status = PENDING} 的终结 CAS、终结同写 next_attempt_ms = now）。不做对侧账，只把终结回调与失效交给 Listener。
 * 每次调用写进 journal；{@link #failure} 非 null 时下一次写抛它（依赖故障）。线程安全（每行按对象锁）。
 */
public class InMemoryAssetStore implements GuildAssetStore {

    public final Map<Long, GuildAssetOpRow> rows = new ConcurrentHashMap<>();
    public final List<String> journal = Collections.synchronizedList(new ArrayList<>());
    public final List<FinalizedOp> finalized = Collections.synchronizedList(new ArrayList<>());
    /** 非 null 时下一次 reschedule / finalize 抛它（只抛一次）。 */
    public volatile RuntimeException failure;
    /** {@link #pendingByClass} 的答复；分类口径在真 SQL 里，见 {@code JdbcGuildAssetStoreUnitTest}。null = 读不出来。 */
    public volatile List<PendingGroup> pendingGroups = List.of();
    /** 领取之后、回读之前插一脚（模拟人工终结抢先 / 换令牌）。 */
    public volatile Consumer<Long> afterClaimCas;
    private final Listener listener;

    public InMemoryAssetStore(Listener listener) {
        this.listener = listener == null ? Listener.NONE : listener;
    }

    public InMemoryAssetStore() {
        this(Listener.NONE);
    }

    /** 插一行 PENDING（测试准备数据）。 */
    public GuildAssetOpRow insert(GuildAssetOpRow row) {
        rows.put(row.getOpId(), row);
        return row;
    }

    /** 一行 PENDING 指令的缺省形状（捐献：流 1、tx 24、一笔货币）。 */
    public static GuildAssetOpRow.Builder pending(long opId, long playerId, long seq, AssetBundle bundle) {
        return GuildAssetOpRow.newBuilder().setOpId(opId).setPlayerId(playerId).setStream(1).setSeq(seq).setGuildId(77)
                .setKind(GuildAssetOpKind.GUILD_ASSET_OP_KIND_DONATE).setStatus(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING)
                .setPayload(bundle.toByteString()).setRefId(1).setRefCount(1).setTxType(24).setStreamEpoch(1_700_000_000_000L)
                .setCreatedMs(1_000).setUpdatedMs(1_000);
    }

    public GuildAssetOpRow row(long opId) {
        return rows.get(opId);
    }

    private RuntimeException takeFailure() {
        RuntimeException e = failure;
        failure = null;
        return e;
    }

    @Override
    public List<OpKey> listDue(long nowMs, int limit, Deadline deadline) {
        journal.add("listDue");
        List<GuildAssetOpRow> due = new ArrayList<>();
        for (GuildAssetOpRow r : rows.values()) {
            if (r.getStatus() == GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING
                    && Long.compareUnsigned(r.getNextAttemptMs(), nowMs) <= 0
                    && Long.compareUnsigned(r.getLeaseUntilMs(), nowMs) < 0) {
                due.add(r);
            }
        }
        due.sort(Comparator.comparingLong(GuildAssetOpRow::getNextAttemptMs).thenComparingLong(GuildAssetOpRow::getOpId));
        return due.stream().limit(Math.max(0, limit)).map(r -> new OpKey(r.getOpId(), r.getPlayerId())).toList();
    }

    @Override
    public ClaimResult claim(OpKey key, long nowMs, long leaseUntilMs, long poisonUntilMs, long token, Deadline deadline) {
        long opId = key.opId();
        journal.add("claim " + opId);
        GuildAssetOpRow r = rows.get(opId);
        synchronized (this) {
            if (r == null || r.getPlayerId() != key.playerId() || r.getStatus() != GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING
                    || Long.compareUnsigned(r.getLeaseUntilMs(), nowMs) >= 0) {
                return Lost.INSTANCE;
            }
            long prevLastSend = r.getLastSendMs();
            if (prevLastSend == 0L) {
                prevLastSend = Long.compareUnsigned(r.getCreatedMs(), r.getUpdatedMs()) >= 0
                        ? r.getCreatedMs() : r.getUpdatedMs();
            }
            long foldedLastSend = Long.compareUnsigned(prevLastSend, r.getLeaseUntilMs()) >= 0
                    ? prevLastSend : r.getLeaseUntilMs();
            rows.put(opId, r.toBuilder().setLastSendMs(foldedLastSend).setLeaseUntilMs(leaseUntilMs)
                    .setLeaseToken(token).setUpdatedMs(nowMs).build());
        }
        Consumer<Long> hook = afterClaimCas;
        if (hook != null) {
            hook.accept(opId);
        }
        r = rows.get(opId);
        if (r.getStatus() != GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING || r.getLeaseToken() != token) {
            return Lost.INSTANCE;
        }
        try {
            return new Claimed(AssetOp.of(r));
        } catch (InvalidProtocolBufferException e) {
            rows.put(opId, r.toBuilder().setLastOutcome(0).setNextAttemptMs(poisonUntilMs).setLeaseUntilMs(0).setUpdatedMs(nowMs)
                    .build());
            return new Poisoned("op_id=" + opId + ": " + e.getMessage());
        }
    }

    @Override
    public synchronized RescheduleResult reschedule(AssetOp op, long nextAttemptMs, AssetOpResult answer, long nowMs,
                                                    Deadline settle) {
        journal.add("reschedule " + op.opId() + " next=" + nextAttemptMs + " outcome=" + answer.outcomeNumber() + " reason="
                + answer.reason() + " durable=" + answer.durable());
        RuntimeException e = takeFailure();
        if (e != null) {
            throw e;
        }
        GuildAssetOpRow r = rows.get(op.opId());
        if (r == null || r.getStatus() != GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING || r.getLeaseToken() != op.leaseToken()) {
            return RescheduleResult.LEASE_LOST;
        }
        long nextLastSend = answer.local()
                ? r.getLastSendMs()
                : (Long.compareUnsigned(r.getLastSendMs(), nowMs) >= 0 ? r.getLastSendMs() : nowMs);
        rows.put(op.opId(), r.toBuilder().setAttempts(r.getAttempts() + 1).setNextAttemptMs(nextAttemptMs).setLeaseUntilMs(0)
                .setDurable(answer.durable() ? 1 : 0).setLastOutcome(answer.outcomeNumber()).setLastReason(answer.reason())
                .setLastSendMs(nextLastSend).setUpdatedMs(nowMs).build());
        return RescheduleResult.RESCHEDULED;
    }

    @Override
    public FinalizeResult finalizeOp(OpKey key, AssetOpStatus status, AssetOpResult result, long nowMs, DeliveryOrigin origin,
                                     Deadline settle) {
        long opId = key.opId();
        journal.add("finalize " + opId + " " + status.label() + " " + origin);
        RuntimeException e = takeFailure();
        if (e != null) {
            throw e;
        }
        GuildAssetOpRow r;
        synchronized (this) {
            r = rows.get(opId);
            if (r == null || r.getPlayerId() != key.playerId() || r.getStatus() != GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING) {
                return FinalizeResult.NOT_FINALIZED;
            }
            rows.put(opId, r.toBuilder().setStatus(AssetOpStatus.toRecord(status)).setDurable(1)
                    .setLastOutcome(result.outcomeNumber()).setLastReason(result.reason())
                    .setReasonTipId(status == AssetOpStatus.REJECTED ? result.reason() : 0).setLeaseUntilMs(0)
                    .setNextAttemptMs(nowMs).setUpdatedMs(nowMs).build());
        }
        FinalizedOp op = new FinalizedOp(opId, r.getPlayerId(), r.getGuildId(), r.getKind(), status, origin, false);
        finalized.add(op);
        listener.finalized(op);
        return new FinalizeResult(true, op, Counterparty.NONE);
    }

    @Override
    public FinalizeResult resolveManuallyIfQuiet(ManualResolution resolution, QuietWitness witness, long nowMs,
                                                 Deadline deadline) {
        String invalid = resolution.validate();
        if (invalid != null) {
            throw new IllegalArgumentException(invalid);
        }
        journal.add("resolve " + resolution.opId() + " " + resolution.status().label() + " by " + resolution.operator());
        GuildAssetOpRow r;
        synchronized (this) {
            r = rows.get(resolution.opId());
            if (r == null || r.getStatus() != GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING || !witness.equals(QuietWitness.of(r))) {
                return FinalizeResult.NOT_FINALIZED;
            }
            rows.put(resolution.opId(), r.toBuilder().setStatus(AssetOpStatus.toRecord(resolution.status()))
                    .setResolvedBy(resolution.operator()).setResolveReason(resolution.reason()).setLeaseUntilMs(0)
                    .setNextAttemptMs(nowMs).setUpdatedMs(nowMs).build());
        }
        FinalizedOp op = new FinalizedOp(resolution.opId(), r.getPlayerId(), r.getGuildId(), r.getKind(), resolution.status(),
                DeliveryOrigin.MANUAL, false);
        finalized.add(op);
        listener.finalized(op);
        return new FinalizeResult(true, op, Counterparty.NONE);
    }

    @Override
    public List<OpKey> listPendingByPlayer(long playerId, Deadline deadline) {
        journal.add("listPendingByPlayer " + playerId);
        RuntimeException e = takeFailure();
        if (e != null) {
            throw e;
        }
        return pendingRows().filter(r -> r.getPlayerId() == playerId)
                .sorted(Comparator.comparingLong(GuildAssetOpRow::getCreatedMs).thenComparingLong(GuildAssetOpRow::getOpId))
                .map(r -> new OpKey(r.getOpId(), r.getPlayerId())).toList();
    }

    @Override
    public List<OpKey> listAbandonCandidates(long createdBeforeMs, long afterOpId, int limit, Deadline deadline,
                                             WorkShard.SqlFilter owned) {
        return pendingRows().filter(r -> r.getCreatedMs() < createdBeforeMs && r.getOpId() > afterOpId)
                .sorted(Comparator.comparingLong(GuildAssetOpRow::getOpId)).limit(limit)
                .map(r -> new OpKey(r.getOpId(), r.getPlayerId())).toList();
    }

    private Stream<GuildAssetOpRow> pendingRows() {
        return rows.values().stream().filter(r -> r.getStatus() == GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING);
    }

    /** 这一行还由本次领取持有。 */
    private boolean held(AssetOp op) {
        GuildAssetOpRow r = rows.get(op.opId());
        return r != null && r.getStatus() == GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING && r.getLeaseToken() == op.leaseToken();
    }

    @Override
    public synchronized FinalizeResult abandon(AssetOp op, long nowMs, Deadline deadline) {
        journal.add("abandon " + op.opId());
        RuntimeException e = takeFailure();
        if (e != null) {
            throw e;
        }
        if (!held(op)) {
            return FinalizeResult.NOT_FINALIZED;
        }
        GuildAssetOpRow r = rows.get(op.opId());
        rows.put(op.opId(), r.toBuilder().setStatus(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_ABANDONED).setLeaseUntilMs(0)
                .setNextAttemptMs(nowMs).setUpdatedMs(nowMs).build());
        FinalizedOp done = new FinalizedOp(op.opId(), r.getPlayerId(), r.getGuildId(), r.getKind(), AssetOpStatus.ABANDONED,
                DeliveryOrigin.LOOP, false);
        finalized.add(done);
        listener.finalized(done);
        return new FinalizeResult(true, done, Counterparty.NONE);
    }

    @Override
    public synchronized boolean releaseLease(AssetOp op, long nowMs, Deadline deadline) {
        journal.add("release " + op.opId());
        if (!held(op)) {
            return false;
        }
        rows.put(op.opId(), rows.get(op.opId()).toBuilder().setLeaseUntilMs(0).setUpdatedMs(nowMs).build());
        return true;
    }

    @Override
    public List<PendingGroup> pendingByClass(Deadline deadline) {
        if (pendingGroups == null) {
            throw new IllegalStateException("database is overloaded");
        }
        return pendingGroups;
    }

    @Override
    public Optional<GuildAssetOpRow> getOp(long opId, Deadline deadline) {
        return Optional.ofNullable(rows.get(opId));
    }

    @Override
    public List<GuildAssetOpRow> listStuck(long createdBeforeMs, int limit, Deadline deadline) {
        return rows.values().stream()
                .filter(r -> r.getStatus() == GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING
                        && Long.compareUnsigned(r.getCreatedMs(), createdBeforeMs) < 0)
                .sorted(Comparator.comparingLong(GuildAssetOpRow::getCreatedMs).thenComparingLong(GuildAssetOpRow::getOpId))
                .limit(Math.max(0, limit)).toList();
    }

    @Override
    public CleanupReport cleanupOnce(long nowMs, Duration terminalRetention, Duration counterRetention) {
        journal.add("cleanup");
        return new CleanupReport(0, 0, 0);
    }

    @Override
    public long terminalCleanupWatermark(Deadline deadline) {
        return 0; // 此替身从不删除终态行。
    }

    @Override
    public AppliedOpsPage listAppliedSince(AppliedOpsQuery query, Deadline deadline) {
        String invalid = query.invalidReason();
        if (invalid != null) {
            throw new IllegalArgumentException(invalid);
        }
        List<GuildAssetOpRow> hits = rows.values().stream()
                .filter(r -> (r.getStatus() == GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_APPLIED
                        || r.getStatus() == GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_APPLIED_PARTIAL)
                        && Long.compareUnsigned(r.getNextAttemptMs(), query.sinceMs()) > 0
                        && query.playerIds().contains(r.getPlayerId())
                        && Long.compareUnsigned(r.getOpId(), query.afterOpId()) > 0)
                .sorted((x, y) -> Long.compareUnsigned(x.getOpId(), y.getOpId()))
                .limit(query.limit() + 1L).toList();
        long next = 0;
        if (hits.size() > query.limit()) {
            hits = hits.subList(0, query.limit());
            next = hits.getLast().getOpId();
        }
        return new AppliedOpsPage(hits.stream().map(r -> new AppliedOpBrief(r.getOpId(), r.getPlayerId(), r.getGuildId(),
                r.getStream(), r.getKindValue(), r.getStatusValue(), r.getFundsDelta(), r.getContributionDelta(),
                r.getUpdatedMs())).toList(), next);
    }
}
