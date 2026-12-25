package com.game.inbox.store;

import com.game.inbox.metrics.InboxMetrics.TableUsage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 收件箱一张表的容量预算（取值同 mmorpg {@code go/player_inbox/internal/inbox/loops.go} 的 {@code TableBudgets}）。超了只报告：条目与收据是
 * 永久保留的，要不要归档由人定。平均行长单列一项，防的是「行数不多、每行却很大」，那种从行数上看不出来。
 */
public record CapacityBudget(long maxRows, long maxDataBytes, long maxAvgRowBytes) {

    private static final long GIB = 1L << 30;

    static final Map<String, CapacityBudget> TABLES = Map.of(
            InboxSql.STREAM_TABLE, new CapacityBudget(5_000_000, 2 * GIB, 2048),
            InboxSql.ITEM_TABLE, new CapacityBudget(50_000_000, 40 * GIB, 8192),
            InboxSql.AUDIT_TABLE, new CapacityBudget(50_000_000, 20 * GIB, 4096),
            // 只装还没投进送礼方收件箱的退款，正常时近乎为空；行数上来说明退款循环卡住了
            InboxGiftStore.REFUND_TABLE, new CapacityBudget(1_000_000, GIB, 1024),
            InboxGiftStore.LEDGER_TABLE, new CapacityBudget(50_000_000, 20 * GIB, 1024));

    /** 判平均行长所需的最少行数：表最少占一页（16 KB），只有几行时统计出来的平均行长是页大小除以行数，不是行宽。 */
    private static final long AVG_ROW_MIN_ROWS = 100;

    /** 超预算的一项；kind = rows / bytes / avg_row_bytes。 */
    public record Overrun(String kind, long actual, long budget) {
    }

    /** 这张表超了哪几项；没有预算的表不判。 */
    public static List<Overrun> overruns(TableUsage usage) {
        CapacityBudget budget = TABLES.get(usage.table());
        List<Overrun> overruns = new ArrayList<>();
        if (budget == null) {
            return overruns;
        }
        if (usage.rows() > budget.maxRows) {
            overruns.add(new Overrun("rows", usage.rows(), budget.maxRows));
        }
        if (usage.dataBytes() > budget.maxDataBytes) {
            overruns.add(new Overrun("bytes", usage.dataBytes(), budget.maxDataBytes));
        }
        if (usage.rows() >= AVG_ROW_MIN_ROWS && usage.avgRowBytes() > budget.maxAvgRowBytes) {
            overruns.add(new Overrun("avg_row_bytes", usage.avgRowBytes(), budget.maxAvgRowBytes));
        }
        return overruns;
    }
}
