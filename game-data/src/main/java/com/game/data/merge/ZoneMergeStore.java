package com.game.data.merge;

import com.game.common.zone.MergedZoneResolver;
import com.game.data.merge.pb.ZoneMergeHistoryRow;
import java.io.PrintStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * 不停服合服的写侧（同 mmorpg {@code tools/merge_zone}；步骤见 {@code docs/design/live-zone-merge.md}）。
 *
 * <p>合服只往 {@code zone_merged_into} 写一行「源区 → 目标区」，撤销就是删掉这一行：角色、帮会、上架一行都不动，各服务读的时候用
 * {@link MergedZoneResolver} 解析成最终区。映射每变一次，同一个事务里往 {@code zone_merge_history} 追加一行，撤销之后仍查得到那次合服。
 *
 * <p>所有映射写者串行在 {@code route_meta(id=1)} 的行锁上：判定和写在同一个事务里，事务外读到的不算数。
 */
public final class ZoneMergeStore {

    /** 校验拒绝：什么都没写，原样重跑结论不变。别的异常都是没做成或结局未知，重跑同一条命令是安全的。 */
    public static final class Refused extends RuntimeException {
        Refused(String message) {
            super(message);
        }
    }

    static final int ACTION_MERGE = 1;
    static final int ACTION_UNMERGE = 2;
    /** 与权威的区号上限一致（{@code tools/merge_zone/route_store.go routeZoneMax}）。 */
    private static final int MAX_ZONE = 999_999;
    /** 单条语句的时限，等 {@code route_meta} 的行锁也算在内。 */
    private static final int STATEMENT_SECONDS = 3;

    private record Mapping(int zone, int target, String runId) {
    }

    @FunctionalInterface
    private interface Work {
        String run(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    private interface Row<T> {
        T map(ResultSet row) throws SQLException;
    }

    private final DataSource dataSource;
    private final String operatorPrincipal;

    /** @param operatorPrincipal 真写必须用的库账号（{@code user@host}）；试跑和审计不核 */
    public ZoneMergeStore(DataSource dataSource, String operatorPrincipal) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.operatorPrincipal = operatorPrincipal;
    }

    /** 把 {@code source} 合进 {@code target}；提交即完成。@return 给运维看的结论 */
    public String merge(int source, int target, boolean dryRun) throws SQLException {
        return change(source, target, dryRun, connection -> {
            Map<Integer, Integer> merges = targets(mappings(connection));
            if (Objects.equals(merges.get(source), target)) {
                return "already merged: zone " + source + " -> zone " + target + "; nothing written";
            }
            requireMergeable(merges, source, target);
            if (dryRun) {
                return "[DRY-RUN] would record zone " + source + " -> zone " + target;
            }
            String runId = UUID.randomUUID().toString();
            update(connection, "INSERT INTO zone_merged_into(zone_id,target_zone,run_id,revision) VALUES(?,?,?,1)", source, target, runId);
            appendHistory(connection, runId, ACTION_MERGE, source, target);
            return "merged: zone " + source + " -> zone " + target + ". Services pick it up within one refresh period (5 s)";
        });
    }

    /**
     * 删掉 {@code source → target} 这一行。没搬过数据，所以不要求按相反次序撤销，也不要求映射解析得通（坏表要靠它修）；没有这一行是幂等成功。
     *
     * @return 给运维看的结论
     */
    public String unmerge(int source, int target, boolean dryRun) throws SQLException {
        return change(source, target, dryRun, connection -> {
            Mapping current = mappings(connection).stream().filter(mapping -> mapping.zone() == source).findFirst().orElse(null);
            if (current == null) {
                return "nothing to delete: zone " + source + " is not merged";
            }
            if (current.target() != target) {
                return "nothing to delete: zone " + source + " maps to zone " + current.target() + ", not zone " + target;
            }
            if (dryRun) {
                return "[DRY-RUN] would delete zone " + source + " -> zone " + target;
            }
            update(connection, "DELETE FROM zone_merged_into WHERE zone_id=? AND target_zone=?", source, target);
            appendHistory(connection, current.runId(), ACTION_UNMERGE, source, target);
            return "unmerged: zone " + source + " -> zone " + target
                    + " deleted. Guilds and listings created in the target zone meanwhile stay there; the merge stays in zone_merge_history";
        });
    }

    /**
     * 只读：列出映射、每个源区的最终区和合服历史。
     *
     * @throws Refused 映射解析不通（各服务此时留着旧映射），或有映射在历史里找不到那次合服（不是本工具写的，来历查不到）
     */
    public void audit(PrintStream out) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            out.println("route_meta.writable: " + writable(connection, ""));
            // 先读映射后读历史：两者同一个事务提交，先读到的映射在后读的历史里一定有；反过来，两次读之间的合服会被误报成来历不明
            List<Mapping> mappings = mappings(connection);
            List<ZoneMergeHistoryRow> history = query(connection, "SELECT run_id,action,source_zone,target_zone,operator_name,recorded_ms"
                    + " FROM zone_merge_history ORDER BY recorded_ms,run_id,action", row -> ZoneMergeHistoryRow.newBuilder()
                    .setRunId(row.getString(1)).setAction(row.getInt(2)).setSourceZone(row.getInt(3)).setTargetZone(row.getInt(4))
                    .setOperatorName(row.getString(5)).setRecordedMs(row.getLong(6)).build());

            MergedZoneResolver zones = null;
            String broken = null;
            try {
                zones = MergedZoneResolver.of(targets(mappings));
            } catch (IllegalStateException unresolvable) {
                broken = unresolvable.getMessage();
            }
            out.println("merged zones: " + mappings.size());
            for (Mapping mapping : mappings) {
                out.println("  zone " + mapping.zone() + " -> zone " + mapping.target() + ", final zone "
                        + (zones == null ? "unresolved" : zones.resolveFinalZone(mapping.zone())) + ", run_id " + mapping.runId());
            }
            out.println("merge history: " + history.size() + " event(s)");
            Set<Mapping> recorded = new HashSet<>();
            for (ZoneMergeHistoryRow event : history) {
                boolean merge = event.getAction() == ACTION_MERGE;
                out.println("  " + Instant.ofEpochMilli(event.getRecordedMs()) + (merge ? " merge" : " unmerge") + " zone " + event.getSourceZone()
                        + " -> zone " + event.getTargetZone() + ", run_id " + event.getRunId() + ", by " + event.getOperatorName());
                if (merge) {
                    recorded.add(new Mapping(event.getSourceZone(), event.getTargetZone(), event.getRunId()));
                }
            }
            List<Mapping> untracked = mappings.stream().filter(mapping -> !recorded.contains(mapping)).toList();
            for (Mapping mapping : untracked) {
                out.println("untracked mapping: zone " + mapping.zone() + " -> zone " + mapping.target() + ", run_id " + mapping.runId());
            }
            if (zones == null) {
                throw new Refused("zone_merged_into does not resolve, services keep their previous mapping until it is repaired: " + broken);
            }
            Set<Integer> finals = new TreeSet<>();
            for (Mapping mapping : mappings) {
                finals.add(zones.resolveFinalZone(mapping.zone()));
            }
            for (int last : finals) {
                out.println("final zone " + last + " includes zones " + zones.memberZonesOf(last));
            }
            if (!untracked.isEmpty()) {
                throw new Refused(untracked.size() + " mapping(s) have no merge event in zone_merge_history, so who wrote them cannot be told;"
                        + " check them, then unmerge and merge again with this tool");
            }
        }
    }

    /**
     * 写入前的判定，顺序同权威 {@code decideMerge}。目标区已被合走时要求直接合进它的最终区：链虽然也解析得通，但以后撤销中间那一跳，
     * 源区会被带回一个已经合走的区。最后把写入后的整张表解析一遍，成环、超过 16 跳、表里已有坏行都拒绝。
     */
    private static void requireMergeable(Map<Integer, Integer> merges, int source, int target) {
        if (merges.containsKey(source)) {
            throw new Refused("zone " + source + " is already merged into zone " + merges.get(source)
                    + ": unmerge that first if the target should change");
        }
        if (merges.containsKey(target)) {
            int last;
            try {
                last = MergedZoneResolver.of(merges).resolveFinalZone(target);
            } catch (IllegalStateException broken) {
                throw new Refused("target zone " + target + " was merged into zone " + merges.get(target)
                        + ", and the mapping does not resolve: " + broken.getMessage());
            }
            throw new Refused(last == source
                    ? "zone " + source + " -> zone " + target + " would form a cycle: zone " + target + " already resolves to zone " + source
                    : "target zone " + target + " was merged into zone " + merges.get(target) + ": merge into its final zone " + last + " instead");
        }
        Map<Integer, Integer> after = new HashMap<>(merges);
        after.put(source, target);
        try {
            MergedZoneResolver.of(after);
        } catch (IllegalStateException broken) {
            throw new Refused("zone " + source + " -> zone " + target + " would leave a mapping that does not resolve: " + broken.getMessage());
        }
    }

    private String change(int source, int target, boolean dryRun, Work work) throws SQLException {
        if (source < 1 || source > MAX_ZONE || target < 1 || target > MAX_ZONE || source == target) {
            throw new Refused("the source and target zones must be two different zones in [1, " + MAX_ZONE + "]");
        }
        try (Connection connection = dataSource.getConnection()) {
            connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            connection.setAutoCommit(false);
            try {
                if (!dryRun) {
                    String account = query(connection, "SELECT CURRENT_USER()", row -> row.getString(1)).getFirst();
                    if (!account.equals(operatorPrincipal)) {
                        throw new Refused("connected as " + account + ", which is not the configured operator principal");
                    }
                }
                if (!writable(connection, dryRun ? "" : " FOR UPDATE")) {
                    throw new Refused("route_meta.writable=0: the route catalog is frozen for maintenance, finish or unfreeze it first");
                }
                String conclusion = work.run(connection);
                if (dryRun) {
                    connection.rollback();
                } else {
                    connection.commit();
                }
                return conclusion;
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        }
    }

    private static boolean writable(Connection connection, String lock) throws SQLException {
        List<Integer> meta = query(connection, "SELECT writable FROM route_meta WHERE id=1" + lock, row -> row.getInt(1));
        if (meta.isEmpty()) {
            throw new Refused("route_meta has no row id=1: this is not a prepared game database, check the JDBC URL");
        }
        return meta.getFirst() != 0;
    }

    private static List<Mapping> mappings(Connection connection) throws SQLException {
        return query(connection, "SELECT zone_id,target_zone,run_id FROM zone_merged_into ORDER BY zone_id",
                row -> new Mapping((int) row.getLong(1), (int) row.getLong(2), row.getString(3)));
    }

    private static Map<Integer, Integer> targets(List<Mapping> mappings) {
        Map<Integer, Integer> targets = new HashMap<>();
        mappings.forEach(mapping -> targets.put(mapping.zone(), mapping.target()));
        return targets;
    }

    /** 操作员取库里的 {@code CURRENT_USER()}，时刻取库时钟，都不用本进程自报的值。 */
    private static void appendHistory(Connection connection, String runId, int action, int source, int target) throws SQLException {
        // 乘十进制系数：H2 的 UNIX_TIMESTAMP 是整数，直接乘 1000 会溢出
        long now = query(connection, "SELECT UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000.000", row -> row.getBigDecimal(1).longValue()).getFirst();
        update(connection, "INSERT INTO zone_merge_history(run_id,action,source_zone,target_zone,operator_name,recorded_ms)"
                + " VALUES(?,?,?,?,CURRENT_USER(),?)", runId, action, source, target, now);
    }

    private static <T> List<T> query(Connection connection, String sql, Row<T> mapper) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(STATEMENT_SECONDS);
            try (ResultSet rows = statement.executeQuery()) {
                List<T> values = new ArrayList<>();
                while (rows.next()) {
                    values.add(mapper.map(rows));
                }
                return values;
            }
        }
    }

    /** 本类每条写都恰好改一行；不是一行说明有绕开 {@code route_meta} 行锁的写者，整个事务回滚。 */
    private static void update(Connection connection, String sql, Object... arguments) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(STATEMENT_SECONDS);
            for (int i = 0; i < arguments.length; i++) {
                statement.setObject(i + 1, arguments[i]);
            }
            int changed = statement.executeUpdate();
            if (changed != 1) {
                throw new SQLException("expected to change one row but changed " + changed + ": " + sql);
            }
        }
    }
}
