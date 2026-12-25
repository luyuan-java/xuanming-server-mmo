package com.game.inbox.store;

import static com.game.inbox.store.InboxSql.ITEM_TABLE;
import static com.game.inbox.store.InboxSql.PENDING;
import static com.game.inbox.store.InboxSql.STREAM_PK;
import static com.game.inbox.store.InboxSql.STREAM_TABLE;
import static com.game.inbox.store.InboxSql.u32;
import static com.game.inbox.store.InboxSql.u64;

import com.game.common.deadline.Deadline;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.inbox.metrics.InboxMetrics;
import com.game.inbox.metrics.InboxMetrics.ScanGauges;
import com.game.inbox.metrics.InboxMetrics.TableUsage;
import com.game.inbox.notify.Notifier;
import com.game.inbox.notify.NotifyResult;
import com.game.common.inbox.InboxShards;
import com.game.proto.player_inbox.PlayerInboxDomain;
import com.game.proto.player_inbox.PlayerInboxItemState;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 后台循环用到的存储操作（mmorpg {@code store_maintenance.go}；设计 §6.3、§9.1、§9.4）。读不加领域锁，写先取路由/P短事务，不持流行锁：
 * 终态原收据永久保留；提醒清零 / 推迟都是 next_seq CAS，领导者切换期间重叠执行也无害。线程安全。
 */
public final class InboxMaintenanceStore {

    private static final Logger log = LoggerFactory.getLogger(InboxMaintenanceStore.class);

    /** 后台循环里单条语句的预算。 */
    public static final Duration STATEMENT_BUDGET = Duration.ofSeconds(2);
    /**
     * 扫描型 gauge 每条语句在一个分片里最多数的行数。离线玩家的未决行只涨不降，全数一遍会越来越慢；任何一片读失败整轮作废，慢到超时之后告警用的
     * 读数就停在旧值上。数到上限的那一项是下界。
     */
    static final int GAUGE_ROWS_PER_SHARD = 1000;
    /** 补发里单次提醒（读位置、调 scene）的预算（mmorpg {@code NotifyTimeout × 5}）。 */
    public static final Duration RESEND_NOTIFY_TIMEOUT = InboxStore.NOTIFY_TIMEOUT.multipliedBy(5);

    /**
     * 一条到期待补发的提醒：读出当时的 next_seq 作 CAS 令牌，流行的 updated_ms 作退避起算点（不晚于这条提醒真正开始悬着的时刻：
     * notify_due_ms 只由入箱置成 now，同一条语句把 updated_ms 也写成同一个 now；之后的写只会把 updated_ms 往后推）。
     */
    public record NotifyDue(long playerId, PlayerInboxDomain domain, long nextSeq, long pendingSinceMs) {
    }

    private final AuthorityJdbc jdbc;
    private final Notifier notifier;
    private final InboxMetrics metrics;
    private final LongSupplier nowMs;

    public InboxMaintenanceStore(AuthorityJdbc jdbc, Notifier notifier, InboxMetrics metrics, LongSupplier nowMs) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.notifier = Objects.requireNonNull(notifier, "notifier");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.nowMs = Objects.requireNonNull(nowMs, "nowMs");
    }

    private static Deadline statement() {
        return Deadline.after(STATEMENT_BUDGET.toMillis());
    }

    // ================================================================ 提醒补发（设计 §6.3）

    /** 一个分片里到期的提醒：notify_due_ms ∈ [1, dueBeforeMs]，最多 limit 条（走 (shard, notify_due_ms) 索引）。 */
    public List<NotifyDue> dueNotifications(int shard, long dueBeforeMs, int limit) throws SQLException {
        List<long[]> rows = jdbc.read(statement(), s -> s.list("SELECT `player_id`, `domain`, `next_seq`, `updated_ms` FROM " + STREAM_TABLE
                        + " WHERE `shard` = ? AND `notify_due_ms` BETWEEN 1 AND ? LIMIT ?",
                row -> new long[] {InboxSql.u64(row, "player_id"), InboxSql.u32(row, "domain"), InboxSql.u64(row, "next_seq"),
                        InboxSql.u64(row, "updated_ms")}, shard, u64(dueBeforeMs), limit));
        List<NotifyDue> out = new ArrayList<>(rows.size());
        for (long[] row : rows) {
            InboxSql.checkRowShard(shard, row[0]);
            PlayerInboxDomain domain = PlayerInboxDomain.forNumber((int) row[1]);
            out.add(new NotifyDue(row[0], domain == null ? PlayerInboxDomain.UNRECOGNIZED : domain, row[2], row[3]));
        }
        return out;
    }

    /**
     * 给一条到期提醒补发一次（评审 L6）：
     * <ul>
     *   <li>落定（送达 / 离线 / 等待落点 / 送不到）：按读出时的 next_seq 做 CAS 置 0；</li>
     *   <li>NODE_MISSING 且已悬满 1 小时：同样 CAS 置 0，打 ERROR；</li>
     *   <li>其余没落定：在同一个 next_seq CAS 里把 notify_due_ms 推到 now + 退避（30s 起、按已悬时长翻倍、封顶 30min），到点之前不再被扫到。</li>
     * </ul>
     * CAS 失败都无害：这期间又有新的入箱，notify_due_ms 已被它写成 now，补发照常尽快处理。
     */
    public NotifyResult resendNotify(NotifyDue due) {
        NotifyResult result = notifier.notify(due.playerId(), due.domain(), RESEND_NOTIFY_TIMEOUT);
        try {
            if (result.settled()) {
                InboxStore.clearNotifyDue(statement(), jdbc, due.playerId(), due.domain(), due.nextSeq());
                return result;
            }
            long now = nowMs.getAsLong();
            if (NotifyResult.givesUp(result, now, due.pendingSinceMs())) {
                log.error("[PlayerInbox] notify resend gave up after {} minutes: the target node is still missing from the node directory player={}"
                                + " domain={}; the location record points at a node that is gone, the next landing fetch delivers",
                        (now - due.pendingSinceMs()) / 60_000, Long.toUnsignedString(due.playerId()), due.domain().getNumber());
                InboxStore.clearNotifyDue(statement(), jdbc, due.playerId(), due.domain(), due.nextSeq());
                return result;
            }
            long dueMs = NotifyResult.retryDueMs(now, due.pendingSinceMs());
            deferNotifyDue(due, dueMs);
        } catch (SQLException e) {
            // 清零 / 推迟失败只是这一行下一轮还会被扫到（退避前的行为），不丢提醒
            log.warn("[PlayerInbox] updating notify_due after a resend failed player={} domain={} result={}: {}, the next round retries",
                    Long.toUnsignedString(due.playerId()), due.domain().getNumber(), result.label(), e.toString());
        }
        return result;
    }

    /** 把一条没落定的提醒推迟到 dueMs，与清零同一个 next_seq CAS 令牌；<b>不碰 updated_ms</b>（它是退避的起算点）。 */
    boolean deferNotifyDue(NotifyDue due, long dueMs) throws SQLException {
        int shard = InboxShards.rowShard(due.playerId());
        Deadline budget = statement();
        return jdbc.tx(budget, s -> {
            InboxSql.lockPlayer(s, budget, due.playerId());
            return s.update("UPDATE " + STREAM_TABLE + " SET `notify_due_ms` = ? WHERE " + STREAM_PK
                        + " AND `next_seq` = ? AND `notify_due_ms` <> 0", u64(dueMs), shard, u64(due.playerId()), u32(due.domain().getNumber()),
                u64(due.nextSeq()));
        }) == 1;
    }

    // ================================================================ 扫描型 gauge（设计 §9.4）

    /**
     * 扫一遍全部分片，算出扫描型 gauge（只由领导者调用）。任何一个分片读失败整轮作废（抛出、不更新 gauge），不拿半套分片的数刷看板。
     * 告警用的「近期已投递」与只进看板的「搁得最久的未决行」分两条语句读：前者只看近 24 小时写过的行，陈年积压再多也拖不慢、挤不掉它。
     *
     * @param notifyOverdueBeforeMs  notify_due_ms 非 0、且流行最后一次写入不晚于它的流计入 notify.backlog（悬了 5 分钟以上；按 updated_ms 而不按
     *                               notify_due_ms 算：没落定的提醒 notify_due_ms 被推到了未来）
     * @param deliveredStaleBeforeMs 已投递未确认、最后一次投递早于它的行算陈旧，只进 delivered.unacked.stale，不进告警口径的三项（评审 M4）
     */
    public ScanGauges scanGauges(long nowMs, long notifyOverdueBeforeMs, long deliveredStaleBeforeMs, java.util.function.BooleanSupplier stop)
            throws SQLException {
        long openItems = 0;
        long deliveredUnacked = 0;
        long deliveredStale = 0;
        long maxDelivery = 0;
        long oldestCreated = 0;
        long oldestDelivered = 0;
        long backlog = 0;
        for (int shard = 0; shard < InboxShards.SHARD_COUNT; shard++) {
            if (stop.getAsBoolean()) {
                throw new SQLException("gauge scan interrupted: leadership lost or shutting down");
            }
            final int s0 = shard;
            // 投递把 last_delivered_ms 与 updated_ms 写成同一时刻，之后 updated_ms 只会更晚，所以先按 updated_ms 截止（走索引）不漏行
            long[] recent = jdbc.read(statement(), s -> s.one("SELECT COUNT(*) AS n, COALESCE(MAX(`delivery_count`), 0) AS max_delivery,"
                            + " COALESCE(MIN(`last_delivered_ms`), 0) AS min_delivered FROM (SELECT `delivery_count`, `last_delivered_ms` FROM "
                            + ITEM_TABLE + " WHERE `shard` = ? AND `state` = ? AND `updated_ms` >= ? AND `delivery_count` > 0"
                            + " AND `last_delivered_ms` >= ? ORDER BY `updated_ms` LIMIT ?) AS recently_delivered",
                    row -> new long[] {row.getLong("n"), row.getLong("max_delivery"), InboxSql.u64(row, "min_delivered")}, s0, PENDING,
                    u64(deliveredStaleBeforeMs), u64(deliveredStaleBeforeMs), GAUGE_ROWS_PER_SHARD));
            long[] idle = jdbc.read(statement(), s -> s.one("SELECT COUNT(*) AS n,"
                            + " COALESCE(SUM(CASE WHEN `delivery_count` > 0 AND `last_delivered_ms` < ? THEN 1 ELSE 0 END), 0) AS stale,"
                            + " COALESCE(MIN(`created_ms`), 0) AS min_created FROM (SELECT `delivery_count`, `last_delivered_ms`, `created_ms` FROM "
                            + ITEM_TABLE + " WHERE `shard` = ? AND `state` = ? ORDER BY `updated_ms` LIMIT ?) AS longest_idle",
                    row -> new long[] {row.getLong("n"), row.getLong("stale"), InboxSql.u64(row, "min_created")},
                    u64(deliveredStaleBeforeMs), s0, PENDING, GAUGE_ROWS_PER_SHARD));
            backlog += jdbc.read(statement(), s -> s.count("SELECT COUNT(*) FROM (SELECT 1 FROM " + STREAM_TABLE
                    + " WHERE `shard` = ? AND `notify_due_ms` >= 1 AND `updated_ms` <= ? LIMIT ?) AS overdue", s0, u64(notifyOverdueBeforeMs),
                    GAUGE_ROWS_PER_SHARD));
            deliveredUnacked += recent[0];
            maxDelivery = Math.max(maxDelivery, recent[1]);
            oldestDelivered = minNonZero(oldestDelivered, recent[2]);
            openItems += idle[0];
            deliveredStale += idle[1];
            oldestCreated = minNonZero(oldestCreated, idle[2]);
        }
        return new ScanGauges(openItems, ageSeconds(nowMs, oldestCreated), deliveredUnacked, ageSeconds(nowMs, oldestDelivered),
                deliveredStale, maxDelivery, backlog);
    }

    static long minNonZero(long a, long b) {
        if (a == 0) {
            return b;
        }
        if (b == 0) {
            return a;
        }
        return Long.compareUnsigned(a, b) <= 0 ? a : b;
    }

    /** sinceMs 距 nowMs 的秒数；sinceMs 为 0（没有这类行）或不早于 nowMs（时钟回拨）时为 0。 */
    static double ageSeconds(long nowMs, long sinceMs) {
        if (sinceMs == 0 || Long.compareUnsigned(sinceMs, nowMs) >= 0) {
            return 0;
        }
        return (nowMs - sinceMs) / 1000.0;
    }

    // ================================================================ 终态载荷置空

    // 终态行不会再被投递、也不会改回 PENDING，载荷只剩客诉与排查用；过了保留期就置空。行、唯一收据、摘要与原归属都留着：判重与收据查询只核摘要。

    /** 一个分片里终态行最早的 updated_ms；没有终态行 → 0。每个终态各读索引 (shard, state, updated_ms) 的头一项。 */
    public long oldestTerminalMs(int shard) throws SQLException {
        long oldest = 0;
        for (PlayerInboxItemState state : List.of(PlayerInboxItemState.PLAYER_INBOX_ITEM_APPLIED,
                PlayerInboxItemState.PLAYER_INBOX_ITEM_REJECTED, PlayerInboxItemState.PLAYER_INBOX_ITEM_VOIDED)) {
            Long first = jdbc.read(statement(), s -> s.one("SELECT `updated_ms` FROM " + ITEM_TABLE
                            + " WHERE `shard` = ? AND `state` = ? ORDER BY `updated_ms` ASC LIMIT 1", row -> InboxSql.u64(row, "updated_ms"), shard,
                    state.getNumber()));
            oldest = minNonZero(oldest, first == null ? 0 : first);
        }
        return oldest;
    }

    /**
     * 把一个分片里 updated_ms ∈ [fromMs, toMs) 的终态行载荷置空，最多 limit 行，回实际改了几行。已空的行跳过：幂等，成员表短暂不一致时两个副本清
     * 同一片只是各改各的行。不改 updated_ms（它是终结时刻，恢复库之后按它圈定受影响的玩家）。结局未知的 SETTLED_UNKNOWN 不清，留着排查。
     */
    public int clearTerminalPayloads(int shard, long fromMs, long toMs, int limit) throws SQLException {
        return jdbc.tx(statement(), s -> s.update("UPDATE " + ITEM_TABLE + " SET `payload` = ? WHERE `shard` = ? AND `state` IN (?, ?, ?)"
                        + " AND `updated_ms` >= ? AND `updated_ms` < ? AND OCTET_LENGTH(`payload`) > 0 LIMIT ?", new byte[0], shard,
                PlayerInboxItemState.PLAYER_INBOX_ITEM_APPLIED_VALUE, PlayerInboxItemState.PLAYER_INBOX_ITEM_REJECTED_VALUE,
                PlayerInboxItemState.PLAYER_INBOX_ITEM_VOIDED_VALUE, u64(fromMs), u64(toMs), limit));
    }

    // ================================================================ 容量读数

    /** 有容量预算的几张表此刻的行数、数据量与平均行长：只查库里的统计信息，不扫业务表。 */
    public List<TableUsage> tableUsage() throws SQLException {
        List<String> tables = List.copyOf(CapacityBudget.TABLES.keySet());
        return jdbc.read(statement(), s -> s.list("SELECT TABLE_NAME AS table_name, COALESCE(TABLE_ROWS, 0) AS table_rows,"
                        + " COALESCE(DATA_LENGTH, 0) AS data_length, COALESCE(AVG_ROW_LENGTH, 0) AS avg_row_length FROM information_schema.TABLES"
                        + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN (" + String.join(",", Collections.nCopies(tables.size(), "?")) + ")",
                row -> new TableUsage(row.getString("table_name"), row.getLong("table_rows"), row.getLong("data_length"),
                        row.getLong("avg_row_length")), tables.toArray()));
    }
}
