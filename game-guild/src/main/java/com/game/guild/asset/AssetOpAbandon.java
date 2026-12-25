package com.game.guild.asset;

import com.game.common.deadline.Deadline;
import com.game.common.workshard.WorkShard;
import com.game.guild.asset.AssetOpCaller.Delivery;
import com.game.guild.asset.AssetOpMetrics.AbandonSkip;
import com.game.guild.asset.AssetOpMetrics.StoreOp;
import com.game.guild.asset.GuildAssetStore.OpKey;
import com.game.guild.rules.GuildLimits;
import com.game.player.store.asset.AssetSeqState;
import com.game.player.store.asset.PersistedAssetLedger;
import com.game.player.store.asset.PersistedAssetLedgerReader.Owned;
import com.game.player.store.asset.PersistedAssetLedgerReader.Read;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 自动放弃（基线 go/shared/assetop/abandon.go；landing-recovery-sync-digest.md §6.3）：挂了很久、玩家一直离线的未决行终结为
 * {@link AssetOpStatus#ABANDONED}，对侧账同 REJECTED / ABORTED。<b>不可逆</b>，所以只有逐行拿齐六条证据才放弃，缺任何一条都跳过、归还租约：
 * <ol>
 *   <li>行未决，且建行早于 now − abandonAfter；</li>
 *   <li>用普通领取拿到了租约：与重投、落地唤醒互斥，从此到提交之间没有别人能发这一行；</li>
 *   <li>玩家的写权已释放：旧持有者要么已写回并释放，要么此后的存盘全被围栏拒掉，不会再有晚到的账本落库；</li>
 *   <li>距最后一次可能的发送（{@code last_send_ms}）超过安全间隔：没有在途请求；</li>
 *   <li>已落盘账本<b>确定</b>没见过这个序号；见过就按已见的结局正常终结；</li>
 *   <li>带租约令牌提交。</li>
 * </ol>
 * 第 3、5 条出自同一条语句。这是不变量 I7「调用方不自判中止」的窄例外：六条合起来证明 scene 从没应用过、以后也收不到这个序号，
 * 于是「退了对侧账、scene 从未动过资产」是唯一可能的终局。
 *
 * <p>一轮至多 {@link GuildLimits#ASSET_ABANDON_BATCH} 行，按 op_id 翻页，翻到底从头再来。基线由选主的那一个副本全表跑；这里每个副本只看
 * 自己负责的片（与重投、清理同一张分工表），正确性两边都不靠它，靠租约。{@link #runOnce} 阻塞，只在一条线程上调用。
 */
public final class AssetOpAbandon {

    private static final Logger log = LoggerFactory.getLogger(AssetOpAbandon.class);

    private final AssetOpLoop loop;
    private final GuildAssetStore store;
    private final LongFunction<Owned> evidence;
    private final WorkShard.Membership shards;
    private final long abandonAfterMs;
    private final long safetyGapMs;
    private final AssetOpMetrics metrics;
    private final LongSupplier clockMs;
    /** 上一轮看到的最后一个 op_id；不接着翻的话，排在前面的行一直不满足条件时后面的永远轮不到。 */
    private long cursor;

    /**
     * @param evidence 读一名玩家的写权与账本（{@code PersistedAssetLedgerReader#readWithOwner}）
     * @param shards   分工表；null = 看全部片
     */
    public AssetOpAbandon(AssetOpLoop loop, GuildAssetStore store, LongFunction<Owned> evidence, WorkShard.Membership shards,
                          Duration abandonAfter, Duration safetyGap, AssetOpMetrics metrics, LongSupplier clockMs) {
        this.loop = Objects.requireNonNull(loop, "loop");
        this.store = Objects.requireNonNull(store, "store");
        this.evidence = Objects.requireNonNull(evidence, "evidence");
        this.shards = shards;
        this.abandonAfterMs = abandonAfter.toMillis();
        this.safetyGapMs = safetyGap.toMillis();
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    }

    /** 跑一轮，返回放弃了几行。整轮用同一个时刻判定，偏旧只会更保守。 */
    public int runOnce() {
        long nowMs = clockMs.getAsLong();
        long cutoffMs = nowMs - abandonAfterMs;
        WorkShard.SqlFilter owned = shards == null ? WorkShard.SqlFilter.ALL : shards.sqlFilter("guild_asset_op", "player_id");
        List<OpKey> keys;
        try {
            keys = store.listAbandonCandidates(cutoffMs, cursor, GuildLimits.ASSET_ABANDON_BATCH,
                    Deadline.after(GuildLimits.ASSET_STORE_READ_BUDGET_MS), owned);
        } catch (RuntimeException e) {
            metrics.storeError(StoreOp.ABANDON_LIST);
            log.error("[AssetOp] failed to list abandon candidates: {}", e.toString());
            return 0;
        }
        cursor = keys.size() < GuildLimits.ASSET_ABANDON_BATCH ? 0 : keys.getLast().opId();
        int abandoned = 0;
        for (OpKey key : keys) {
            if (!loop.isRunning()) {
                break;
            }
            abandoned += abandonOne(key, cutoffMs, nowMs) ? 1 : 0;
        }
        if (!keys.isEmpty()) {
            log.info("[AssetOp] abandon round finished candidates={} abandoned={}", keys.size(), abandoned);
        }
        return abandoned;
    }

    private boolean abandonOne(OpKey key, long cutoffMs, long nowMs) {
        Optional<AssetOp> claimed = loop.claim(key);
        if (claimed.isEmpty()) {
            // 被别人领走、已终结、毒行，或领取出错（另计 store_errors{claim}）
            metrics.abandonSkipped(AbandonSkip.LEASE_LOST);
            return false;
        }
        AssetOp op = claimed.get();
        AbandonSkip skip = judge(op, cutoffMs, nowMs);
        if (skip != null) {
            metrics.abandonSkipped(skip);
            if (skip != AbandonSkip.LEDGER_SEEN) {
                release(op);
            }
            return false;
        }
        boolean committed;
        try {
            committed = store.abandon(op, clockMs.getAsLong(), Deadline.after(GuildLimits.ASSET_SETTLE_BUDGET_MS)).finalized();
        } catch (RuntimeException e) {
            metrics.storeError(StoreOp.ABANDON);
            metrics.abandonSkipped(AbandonSkip.STORE_ERROR);
            log.error("[AssetOp] failed to abandon pending row op_id={}: {}", Long.toUnsignedString(op.opId()), e.toString());
            // 提交结果不明时，归还租约的条件更新会因为行已终结而落空，同样安全
            release(op);
            return false;
        }
        if (!committed) {
            metrics.abandonSkipped(AbandonSkip.LEASE_LOST);
            return false;
        }
        metrics.abandoned(op.stream());
        // 每一行都是事后人工核对的依据
        log.info("[AssetOp] pending row abandoned op_id={} stream={} seq={} epoch={} created_ms={} last_send_ms={}",
                Long.toUnsignedString(op.opId()), op.stream(), Long.toUnsignedString(op.seq()),
                Long.toUnsignedString(op.streamEpoch()), op.createdMs(), op.lastSendMs());
        return true;
    }

    /** 持租约逐条复核。null = 可以放弃；{@link AbandonSkip#LEDGER_SEEN} = 已按账本里的结局终结，租约不用再还。 */
    private AbandonSkip judge(AssetOp op, long cutoffMs, long nowMs) {
        if (AssetOpDecisions.applyRpcOf(op.stream()).isEmpty() || op.createdMs() == 0 || op.lastSendMs() == 0) {
            // 坏流号的对侧账谁也说不清；没有发送时刻时拿 0 去算间隔，等于第 4 条恒成立
            log.error("[AssetOp] abandon candidate is malformed op_id={} stream={} created_ms={} last_send_ms={}",
                    Long.toUnsignedString(op.opId()), op.stream(), op.createdMs(), op.lastSendMs());
            return AbandonSkip.NOT_CANDIDATE;
        }
        if (Long.compareUnsigned(op.createdMs(), cutoffMs) >= 0) {
            return AbandonSkip.NOT_CANDIDATE;
        }
        Owned owned = evidence.apply(op.playerId());
        switch (owned.ownership()) {
            case UNKNOWN -> {
                log.error("[AssetOp] abandon check cannot read player store op_id={}: {}", Long.toUnsignedString(op.opId()), owned.ledger());
                return AbandonSkip.LEDGER_ERROR;
            }
            case MISSING -> {
                return AbandonSkip.LEDGER_UNKNOWN;
            }
            case HELD -> {
                return AbandonSkip.LOCATED;
            }
            case RELEASED -> {
            }
        }
        if (Long.compareUnsigned(op.lastSendMs(), nowMs) >= 0 || nowMs - op.lastSendMs() < safetyGapMs) {
            return AbandonSkip.RECENT;
        }
        return judgeLedger(op, owned.ledger(), nowMs);
    }

    private AbandonSkip judgeLedger(AssetOp op, Read read, long nowMs) {
        if (!(read instanceof Read.Loaded loaded)) {
            return read instanceof Read.Failed ? AbandonSkip.LEDGER_ERROR : AbandonSkip.LEDGER_UNKNOWN;
        }
        PersistedAssetLedger ledger = loaded.ledger();
        AssetSeqState state = ledger.invalidReason() != null ? AssetSeqState.INVALID
                : ledger.outcomeOf(op.stream(), op.streamEpoch(), op.seq()).state();
        return switch (state) {
            case UNSEEN, AHEAD_OF_WINDOW -> null;
            case APPLIED, REJECTED -> finalizeSeen(op, ledger, nowMs);
            case INVALID, STALE_EPOCH, BEHIND_WINDOW, JUMP_TOO_FAR -> {
                log.info("[AssetOp] abandon skipped, persisted ledger cannot prove seq unseen op_id={} state={}",
                        Long.toUnsignedString(op.opId()), state);
                yield AbandonSkip.LEDGER_UNKNOWN;
            }
        };
    }

    /** 账本里已有结局：走与重投相同的核验与终结（过了截止的行按中止判状态）。没终结成的行，租约已随重排清掉或在这里归还。 */
    private AbandonSkip finalizeSeen(AssetOp op, PersistedAssetLedger ledger, long nowMs) {
        if (!(PersistedLedgerReader.classify(ledger, op) instanceof PersistedLedgerReader.Finalized seen)) {
            log.error("[AssetOp] abandon skipped, persisted outcome belongs to a different request, manual handling required op_id={}",
                    Long.toUnsignedString(op.opId()));
            return AbandonSkip.LEDGER_UNKNOWN;
        }
        var processed = loop.conclude(op, DeliveryOrigin.LOOP, AssetOpDecisions.rpcFor(op, nowMs).orElseThrow(), nowMs,
                Delivery.answered(seen.result()));
        if (!processed.finalized()) {
            release(op);
        }
        return AbandonSkip.LEDGER_SEEN;
    }

    private void release(AssetOp op) {
        try {
            store.releaseLease(op, clockMs.getAsLong(), Deadline.after(GuildLimits.ASSET_SETTLE_BUDGET_MS));
        } catch (RuntimeException e) {
            // 租约会自然过期，代价是这一行晚一个安全间隔才能再判
            metrics.storeError(StoreOp.ABANDON_RELEASE);
            log.error("[AssetOp] failed to release lease after abandon check op_id={}: {}", Long.toUnsignedString(op.opId()), e.toString());
        }
    }
}
