package com.game.data.rollback;

import com.game.data.query.AuditViews;
import com.game.data.query.TransactionLogQueryService;
import com.game.data.recall.IngestCompleteness;
import com.game.data.snapshot.SnapshotDiffService;
import com.game.data.store.TransactionLogEntry;
import com.game.data.store.TransactionLogQuery;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 回档的付款闸（data-ops-spec §4.6.4）：快照之后这些玩家有没有付钱给别的玩家、又没走资产通道——好友赠礼扣的灵石、名匠代打的手工费，由付款方的
 * 场景本地扣，对方经收件箱或邮件收。账本差集、帮会检查、回收逆转都看不到它：付款人回到快照，钱回来了，对方那份还在。
 *
 * <p>依据是资产流水里的 {@link com.game.audit.PaidTo} 标记。流水经 Kafka 入库、又按保留期清理，「查不到」要等于「没付过」，得先证明这名玩家的
 * 流水是全的：都已入库（{@link IngestCompleteness#notIngested}），且起点不早于保留期下界。证明不了的玩家记为不可证明，与有付款一样要
 * {@code acceptDivergence}。
 */
public final class PaymentDivergenceGate {

    /** 起点早于流水保留期的下界，那一段可能已被清理。 */
    static final String LOG_PURGED = "log_purged";
    /** 一个作业列出的付款超过上限，这名玩家的没列全。 */
    static final String TOO_MANY_ROWS = "too_many_rows";

    /**
     * @param rows       快照之后付给别人的流水（逐人、从老到新）
     * @param unprovable 不可证明的玩家 → 原因
     */
    public record Result(List<TransactionLogEntry> rows, Map<Long, String> unprovable) {

        /** 进 CHECK 事件、作业摘要与 dry-run；流水至多 100 条。 */
        public Map<String, Object> view() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("rows", rows.size());
            m.put("sample", rows.stream().limit(100).map(AuditViews::txlog).toList());
            m.put("unprovableCount", unprovable.size());
            m.put("unprovablePlayers", unprovable.entrySet().stream().limit(GuildDivergenceGate.SAMPLE)
                    .map(e -> Map.of("playerId", Long.toUnsignedString(e.getKey()), "reason", e.getValue())).toList());
            return m;
        }
    }

    private final TransactionLogQueryService txlog;
    private final IngestCompleteness ingest;
    private final Duration transactionLogRetention;
    private final Clock clock;

    public PaymentDivergenceGate(TransactionLogQueryService txlog, IngestCompleteness ingest,
                                 Duration transactionLogRetention, Clock clock) {
        this.txlog = txlog;
        this.ingest = ingest;
        this.transactionLogRetention = transactionLogRetention;
        this.clock = clock;
    }

    /**
     * 执行时用。要在夺到归属并沉降之后问：流水不会再变，转发也有时间做完。查库失败照常抛出（作业失败、零写入）。
     *
     * @param sinceByPlayer 每人的起点（{@link GuildDivergenceGate#since}）；空 = 没有要问的
     */
    public Result check(Map<Long, Long> sinceByPlayer, Runnable checkpoint) {
        return sinceByPlayer.isEmpty() ? new Result(List.of(), Map.of())
                : list(sinceByPlayer, ingest.notIngested(sinceByPlayer.keySet()), checkpoint);
    }

    /** dry-run 用：玩家可能还在线、流水可能还在路上，只列已经入库的，不核对是否全。 */
    public Result preview(long playerId, long sinceMs) {
        return list(Map.of(playerId, sinceMs), Map.of(), () -> { });
    }

    private Result list(Map<Long, Long> sinceByPlayer, Map<Long, String> notIngested, Runnable checkpoint) {
        Map<Long, String> unprovable = new TreeMap<>(Long::compareUnsigned);
        unprovable.putAll(notIngested);
        long floor = SnapshotDiffService.evidenceFloorMs(clock.millis(), transactionLogRetention);
        List<TransactionLogEntry> rows = new ArrayList<>();
        sinceByPlayer.forEach((player, since) -> {
            checkpoint.run();
            if (since < floor) {
                unprovable.putIfAbsent(player, LOG_PURGED);
            }
            int room = GuildDivergenceGate.MAX_ROWS - rows.size();
            List<TransactionLogEntry> paid = txlog.scan(TransactionLogQuery.builder().fromPlayer(player)
                    .window(since, Long.MAX_VALUE).paidToOthers(true).build(), room);
            if (paid.size() > room) {
                unprovable.putIfAbsent(player, TOO_MANY_ROWS);
                paid = paid.subList(0, room);
            }
            rows.addAll(paid);
        });
        return new Result(List.copyOf(rows), unprovable);
    }
}
