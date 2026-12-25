package com.game.trade.commerce;

import com.game.api.proto.AssetOpResponse;
import com.game.api.proto.AssetOutcome;
import com.game.common.deadline.Deadline;
import com.game.common.workshard.WorkShard;
import com.game.discovery.asset.PendingClass;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.player.store.asset.AssetLedgerRules;
import com.game.proto.trade.MarketDepthLevel;
import com.game.proto.trade.TradeCommerceWorkflow;
import com.game.table.AssetErrorTip;
import com.game.trade.rules.TradeTips;
import com.game.trade.store.TradeTables;
import com.game.trade.store.pb.TradeAssetOpRow;
import com.game.trade.store.pb.TradeCommerceRow;
import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import java.math.BigInteger;
import java.sql.*;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.ThreadLocalRandom;
import javax.sql.DataSource;

/** 合同、seq及可靠待办的单SQL事务边界；表定义只来自本模块proto。 */
public final class CommerceStore {
    /** 未决窗口背压是可恢复等待，区别于损坏合同，不能转人工或假报失败。 */
    static final class PendingBackpressure extends SQLException {
        PendingBackpressure() {
            super("交易流未决背压");
        }
    }
    /** 资产指令行的完整主键：表按玩家分区，只带 op_id 的语句会把 64 个分区各读一遍。 */
    public record OpKey(long opId, long playerId) {
        static OpKey of(TradeAssetOpRow op) {
            return new OpKey(op.getOpId(), op.getPlayerId());
        }
    }

    /** 一个流里同一类未决指令的行数与最老一条的建立时刻。 */
    record PendingGroup(int stream, PendingClass pendingClass, long rows, long oldestCreatedMs) {
    }

    /** 资产指令状态（契约枚举 TradeAssetOpStatus）。 */
    static final int OP_PENDING = 1, OP_APPLIED = 2, OP_REJECTED = 3, OP_ABORTED = 4, OP_PARTIAL = 5, OP_ABANDONED = 6;
    /** 部分发放的原因码：记到行上之后不再被后来的答复盖掉。 */
    static final int REASON_PARTIAL = AssetErrorTip.asset_error.kAssetPartialApplied_VALUE;
    /** 投过不足这么多次的指令优先取（Go assetop.FreshAttemptLimit）。 */
    private static final int FRESH_ATTEMPTS = 3;
    /** 未决指令的两组读数至多看这么多条，积压再多也不扫全表。 */
    private static final int PENDING_AGE_SCAN_ROWS = 10_000;
    /** 盘口深度：一侧只汇总价格最优的这么多张挂单，最多回这么多档，算一次用两秒。 */
    private static final int DEPTH_ORDERS = 2_000;
    static final int DEPTH_LEVELS = 50;
    private static final long DEPTH_TTL_MS = 2_000;
    /** 撞死锁时一笔事务总共跑几遍（Go commerce_repo.go 的 commerceTxAttempts）。 */
    private static final int TX_ATTEMPTS = 2;
    private static final String COMMERCE_COLUMNS = columns(TradeCommerceRow.getDefaultInstance());
    private static final String OP_COLUMNS = columns(TradeAssetOpRow.getDefaultInstance());
    /** 终态行可以删了：收据已确认、合同已消费（不属于合同的行没有这一条），且终结时刻早于给定时刻。部分发放与未决永不删。 */
    private static final String CLEANABLE_OP = "status IN (2,3,4,6) AND receipt_ack_pending=0"
        + " AND (ref_kind<>2 OR business_consumed=1) AND next_attempt_ms<?";

    private record DepthKey(int marketId, int itemConfigId, int currencyType) {
    }
    /** 盘口两侧，各自最优价在前。 */
    public record MarketDepth(List<MarketDepthLevel> bids, List<MarketDepthLevel> asks) {
    }

    private final DataSource source;
    private final boolean partitioned;
    private final QuoteCache<DepthKey, MarketDepth> depths = new QuoteCache<>(DEPTH_TTL_MS);
    public CommerceStore(DataSource source) {
        this(source, false);
    }
    /** @param partitioned 库里的 trade_asset_op 是否真的分了区（TiDB 才有，见 TidbLayout） */
    public CommerceStore(DataSource source, boolean partitioned) {
        this.source = Objects.requireNonNull(source);
        this.partitioned = partitioned;
    }
    @FunctionalInterface
    public interface Transaction<T> {
        T run(Connection connection) throws SQLException;
    }
    /** COMMIT 发出之后出的错：写进去没有，这里不知道。调用方不能当成没写，要么按幂等键重放，要么先重查。 */
    public static final class CommitOutcomeUnknownException extends SQLException {
        CommitOutcomeUnknownException(Throwable cause) {
            super("commit outcome unknown", cause);
        }
    }
    /**
     * 整笔确定没有写进库时（死锁、锁等待超时、写冲突、提交前断开）从头再跑一遍，所以事务体对外面的变量只赋值、不累加，也不在里面发消息。
     * 提交了没有不确定时不重做，抛 {@link CommitOutcomeUnknownException}。
     */
    public <T> T transaction(Deadline deadline, Transaction<T> action) throws SQLException {
        boolean[] committing = {false};
        for (int attempt = 1;; attempt++) {
            try {
                return runOnce(deadline, action, committing);
            } catch (SQLException | RuntimeException failure) {
                String cause = rolledBackCause(failure, committing[0]);
                if (cause == null && committing[0])
                    throw new CommitOutcomeUnknownException(failure);
                if (cause == null)
                    throw failure;
                AuthorityJdbc.countRolledBack(cause, attempt, failure);
                if (attempt >= TX_ATTEMPTS)
                    throw failure;
                committing[0] = false;
                try {
                    Thread.sleep(ThreadLocalRandom.current().nextLong(8, 13));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw failure;
                }
            }
        }
    }
    /** 事务体可能把库的异常包了一层，沿 cause 链找；null = 不能自动重做。 */
    private static String rolledBackCause(Throwable failure, boolean committing) {
        String cause = null;
        for (Throwable t = failure; t != null && cause == null; t = t.getCause())
            cause = t instanceof SQLException sql ? AuthorityJdbc.rolledBackCause(sql, committing) : null;
        return cause;
    }
    private <T> T runOnce(Deadline deadline, Transaction<T> action, boolean[] committing) throws SQLException {
        active(deadline);
        try (var c = source.getConnection()) {
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            c.setAutoCommit(false);
            try {
                com.game.common.player.PlayerRouteAuthority.requireMeta(c,(int)Math.max(1,Math.min(3,(deadline.remainingMillis()+999)/1000)),true);
                T result = action.run(c);
                active(deadline);
                committing[0] = true;
                c.commit();
                return result;
            } catch (SQLException | RuntimeException | Error error) {
                try {
                    c.rollback();
                } catch (SQLException rollback) {
                    error.addSuppressed(rollback);
                }
                throw error;
            }
        }
    }
    public static void active(Deadline d) throws SQLTimeoutException {
        if (Thread.currentThread().isInterrupted() || d.expired())
            throw new SQLTimeoutException("交易请求预算已结束");
    }
    /** 列名一律带反引号：{@code operator} 是保留字。 */
    private static String columns(Message v) {
        return String.join(",", v.getDescriptorForType().getFields().stream().map(f -> "`" + f.getName() + "`").toList());
    }
    private static void bind(PreparedStatement s, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            Object v = args[i];
            if (v instanceof ByteString b)
                v = b.toByteArray();
            if (v instanceof Long n && n < 0)
                v = new BigInteger(Long.toUnsignedString(n));
            if (v instanceof Integer n && n < 0)
                v = Integer.toUnsignedLong(n);
            s.setObject(i + 1, v);
        }
    }
    public static int execute(Connection c, String sql, Object... args) throws SQLException {
        try (var s = c.prepareStatement(sql)) {
            s.setQueryTimeout(2);
            bind(s, args);
            return s.executeUpdate();
        }
    }
    @SuppressWarnings("unchecked")
    private static <T extends Message> T read(ResultSet rs, T prototype) throws SQLException {
        Message.Builder b = prototype.newBuilderForType();
        for (var f : prototype.getDescriptorForType().getFields()) {
            Object value = switch (f.getType()) {
                case UINT64, FIXED64 -> Long.parseUnsignedLong(rs.getString(f.getName()));
                case UINT32, FIXED32 -> Integer.parseUnsignedInt(rs.getString(f.getName()));
                case INT32, SINT32, SFIXED32 -> rs.getInt(f.getName());
                case INT64, SINT64, SFIXED64 -> rs.getLong(f.getName());
                case BOOL -> rs.getBoolean(f.getName());
                case STRING -> rs.getString(f.getName());
                case BYTES -> ByteString.copyFrom(rs.getBytes(f.getName()));
                default -> throw new SQLException("交易表出现不支持的列类型");
            };
            b.setField(f, value);
        }
        return (T) b.build();
    }
    public static <T extends Message> List<T> query(Connection c, T prototype, String sql, Object... args)
        throws SQLException {
        try (var s = c.prepareStatement(sql)) {
            s.setQueryTimeout(2);
            bind(s, args);
            try (var rs = s.executeQuery()) {
                List<T> result = new ArrayList<>();
                while (rs.next()) result.add(read(rs, prototype));
                return result;
            }
        }
    }
    static <T extends Message> T one(Connection c, T prototype, String table, String where, Object... args)
        throws SQLException {
        var rows = query(c, prototype, "SELECT " + columns(prototype) + " FROM " + table + " WHERE " + where, args);
        return rows.isEmpty() ? null : rows.getFirst();
    }
    /** 只回一行一列整数的查询（计数）。 */
    static int queryInt(Connection c, String sql, Object... args) throws SQLException {
        try (var s = c.prepareStatement(sql)) {
            s.setQueryTimeout(2);
            bind(s, args);
            try (var rs = s.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }
    /** 不开事务的读。 */
    public <T> T read(Transaction<T> action) throws SQLException {
        try (var c = source.getConnection()) {
            return action.run(c);
        }
    }
    /** 能由别的列推出来的列（trade_tables.proto 的 22～26）都在这里算，每次落行都过一遍，业务代码不赋值。 */
    static TradeCommerceRow.Builder withDerivedColumns(TradeCommerceRow.Builder row) {
        boolean settledFill = row.getKind() == 4 && row.getSide() == 0 && row.getStatus() == CommerceRules.SETTLED;
        return row.setOnOrderBook(computeOnOrderBook(row))
            .setWorkShard(WorkShard.shardOf(row.getCommerceId()))
            .setFillSettledMs(settledFill ? row.getUpdatedMs() : 0)
            .setSellerHistoryMs(row.getSellerPlayerId() == 0 ? 0 : row.getCreatedMs())
            .setBuyerHistoryMs(row.getBuyerPlayerId() == 0 ? 0 : row.getCreatedMs());
    }
    /** 仅由插入/重存按 workflow 现算「挂在盘口上」：kind=4 的买卖单且处于 market_open 阶段。 */
    static boolean computeOnOrderBook(com.game.trade.store.pb.TradeCommerceRowOrBuilder row) {
        if (row.getKind() != 4 || row.getSide() == 0 || row.getWorkflowProto().isEmpty()) {
            return false;
        }
        try {
            var workflow = TradeCommerceWorkflow.parseFrom(row.getWorkflowProto());
            return "market_open".equals(workflow.getStage());
        } catch (com.google.protobuf.InvalidProtocolBufferException ignored) {
            return false;
        }
    }

    public static void insert(Connection c, String table, Message row) throws SQLException {
        if (row instanceof TradeCommerceRow commerce) {
            row = withDerivedColumns(commerce.toBuilder()).build();
        }
        insert(c, table, row, "");
    }
    /** 按主键写整行，已有就整行覆盖。 */
    static void upsert(Connection c, String table, Message row) throws SQLException {
        insert(c, table, row, " ON DUPLICATE KEY UPDATE " + String.join(",", row.getDescriptorForType().getFields().stream()
            .map(f -> "`" + f.getName() + "`=VALUES(`" + f.getName() + "`)").toList()));
    }
    private static void insert(Connection c, String table, Message row, String onDuplicate) throws SQLException {
        List<Object> values = new ArrayList<>();
        for (var f : row.getDescriptorForType().getFields()) values.add(row.getField(f));
        execute(c,
            "INSERT INTO " + table + " (" + columns(row) + ") VALUES ("
                + String.join(",", java.util.Collections.nCopies(values.size(), "?")) + ")" + onDuplicate,
            values.toArray());
    }
    /**
     * 按无符号升序锁角色行，回还在的那些。删角就是删 {@code player} 行，缺行 = 角色已删；不看寄售冻结，由调用方决定要不要拒。
     */
    static java.util.Set<Long> lockRoles(Connection c, long... players) throws SQLException {
        var ids = new java.util.TreeSet<Long>(Long::compareUnsigned);
        for (long id : players) if (id != 0) ids.add(id);
        com.game.common.player.PlayerRouteAuthority.lock(c, ids, 2);
        var live = new java.util.HashSet<Long>();
        for (long id : ids)
            if (queryInt(c, "SELECT COUNT(*) FROM player WHERE player_id=?", id) == 1) live.add(id);
        return live;
    }
    /** 新合同/绑定买家的提交互锁：按无符号ID顺序先锁玩家；角色冻结也先取同一锁。对手的角色已删时回「找不到对方」，其余回冲突。 */
    static void lockAssetOwners(Connection c, long me, long... others) throws SQLException {
        var ids = new java.util.TreeSet<Long>(Long::compareUnsigned);
        ids.add(me);
        for (long id : others) if (id != 0) ids.add(id);
        com.game.common.player.PlayerRouteAuthority.lock(c, ids, 2);
        for (long id : ids) {
            try (var statement = c.prepareStatement("SELECT owner_revision,trade_listing_id FROM player WHERE player_id=? FOR UPDATE")) {
                statement.setQueryTimeout(2); bind(statement, id);
                try (var row = statement.executeQuery()) {
                    if (!row.next())
                        throw new CommerceRules.Refusal(id == me ? CommerceRules.CONFLICT : TradeTips.COUNTERPARTY_UNKNOWN);
                    if (nativeRevision(row.getString(1)) <= 0 || !"0".equals(row.getString(2)))
                        throw new CommerceRules.Refusal(CommerceRules.CONFLICT);
                }
            }
        }
    }
    /**
     * 后台合同推进专用的参与者归属锁（对齐 Go role_authority.go:147-150）：
     * 角色已删、账号变更或归属修订号已变更属不可逆失配，抛 {@link CommerceEngine.CorruptContract} 隔离为 MANUAL；
     * 仅角色寄售挂牌冻结（trade_listing_id != 0）属暂态冲突，抛 {@link CommerceRules.Refusal} 延迟重试。
     */
    static void lockAdvanceOwners(Connection c, java.util.Map<Long, com.game.proto.trade.TradeRoleIdentity> owners)
            throws SQLException {
        var sorted = new java.util.TreeMap<Long, com.game.proto.trade.TradeRoleIdentity>(Long::compareUnsigned);
        for (var entry : owners.entrySet()) {
            if (entry.getKey() != 0 && entry.getValue() != null) {
                sorted.put(entry.getKey(), entry.getValue());
            }
        }
        if (sorted.isEmpty()) {
            return;
        }
        com.game.common.player.PlayerRouteAuthority.lock(c, sorted.keySet(), 2);
        checkOwners(c, sorted);
    }
    /** {@link #lockAdvanceOwners} 的核对部分，给已经按次序锁好全部角色行、再逐份合同核对的事务用。 */
    static void checkOwners(Connection c, Map<Long, com.game.proto.trade.TradeRoleIdentity> owners) throws SQLException {
        for (var entry : owners.entrySet()) {
            long id = entry.getKey();
            var expected = entry.getValue();
            if (expected.getAccount().isEmpty() || expected.getOwnerRevision() <= 0) {
                throw new CommerceEngine.CorruptContract("合同参与者原账号或归属修订缺失");
            }
            try (var statement = c.prepareStatement(
                    "SELECT account,owner_revision,trade_listing_id FROM player WHERE player_id=? FOR UPDATE")) {
                statement.setQueryTimeout(2);
                bind(statement, id);
                try (var row = statement.executeQuery()) {
                    if (!row.next()) {
                        throw new CommerceEngine.OwnerChangedContract("合同参与者角色已删除，隔离等待人工介入 player_id=" + Long.toUnsignedString(id));
                    }
                    long currentRevision = nativeRevision(row.getString(2));
                    if (!expected.getAccount().equals(row.getString(1)) || expected.getOwnerRevision() != currentRevision) {
                        throw new CommerceEngine.OwnerChangedContract("合同参与者归属已变更，隔离等待人工介入 player_id=" + Long.toUnsignedString(id));
                    }
                    if (!"0".equals(row.getString(3))) {
                        throw new CommerceRules.Refusal(CommerceRules.CONFLICT);
                    }
                }
            }
        }
    }
    static com.game.proto.trade.TradeRoleIdentity roleIdentity(Connection c, long player) throws SQLException {
        try (var s = c.prepareStatement("SELECT account,owner_revision FROM player WHERE player_id=? FOR UPDATE")) {
            s.setQueryTimeout(2); bind(s, player);
            try (var row = s.executeQuery()) {
                if (!row.next() || row.getString(1) == null || row.getString(1).isEmpty())
                    throw new CommerceRules.Refusal(CommerceRules.CONFLICT);
                return com.game.proto.trade.TradeRoleIdentity.newBuilder().setAccount(row.getString(1))
                    .setOwnerRevision(nativeRevision(row.getString(2))).build();
            }
        }
    }
    /** 角色此刻的名字，写进合同当快照用；调用方已经锁住这名角色。 */
    static String roleName(Connection c, long player) throws SQLException {
        try (var s = c.prepareStatement("SELECT name FROM player WHERE player_id=?")) {
            s.setQueryTimeout(2); bind(s, player);
            try (var row = s.executeQuery()) {
                String name = row.next() ? row.getString(1) : null;
                return name == null ? "" : name;
            }
        }
    }
    private static long nativeRevision(String value) {
        try {
            long revision = Long.parseUnsignedLong(value);
            if (revision > 0) return revision;
        } catch (NumberFormatException invalid) { /* 统一在业务边界拒绝未知或越界原件。 */ }
        throw new SecurityException("Java账号归属修订超出1..LongMax，拒绝继续");
    }
    public TradeCommerceRow get(long id) throws SQLException {
        try (var c = source.getConnection()) {
            return one(c, "commerce_id=?", id);
        }
    }
    public TradeCommerceRow byRequest(String key) throws SQLException {
        try (var c = source.getConnection()) {
            return one(c, "request_key=?", key);
        }
    }
    public TradeCommerceRow lock(Connection c, long id) throws SQLException {
        return one(c, "commerce_id=? FOR UPDATE", id);
    }
    private static TradeCommerceRow one(Connection c, String where, Object arg) throws SQLException {
        return one(c, TradeCommerceRow.getDefaultInstance(), "trade_commerce", where, arg);
    }
    public List<TradeCommerceRow> list(String where, Object... args) throws SQLException {
        try (var c = source.getConnection()) {
            return list(c, where, args);
        }
    }
    public List<TradeCommerceRow> list(Connection c, String where, Object... args) throws SQLException {
        return query(c, TradeCommerceRow.getDefaultInstance(), "SELECT " + COMMERCE_COLUMNS + " FROM trade_commerce WHERE " + where, args);
    }
    /** 到期合同。片号条件打头：它是到期索引的首列，也让别片的积压占不掉本副本的名额。 */
    public List<TradeCommerceRow> due(long now, int limit, WorkShard.SqlFilter owned) throws SQLException {
        return owned.isNone() ? List.of()
            : list(owned.sql() + " AND status IN (1,3,4,6,8) AND updated_ms<=? ORDER BY updated_ms,commerce_id LIMIT ?",
                owned.argsThen(now, limit));
    }

    /**
     * 我的交易（不含官方订单），按建立时刻从早到晚翻页。买卖两侧各走自己的（当事人，历史时刻，合同号）索引，再在库里合起来排：
     * 合同只增不删，写成一个 OR 的话每一页都要读完这名玩家的全部历史。
     */
    public List<TradeCommerceRow> history(long player, long afterCreatedMs, long afterId, int limit) throws SQLException {
        return read(c -> query(c, TradeCommerceRow.getDefaultInstance(),
            historySide("seller") + " UNION ALL " + historySide("buyer") + " ORDER BY created_ms,commerce_id LIMIT ?",
            player, afterCreatedMs, afterCreatedMs, afterId, limit, player, afterCreatedMs, afterCreatedMs, afterId, limit, limit));
    }
    private static String historySide(String party) {
        String at = party + "_history_ms";
        return "(SELECT " + COMMERCE_COLUMNS + " FROM trade_commerce WHERE " + party + "_player_id=? AND kind<>1 AND (" + at + ">? OR ("
            + at + "=? AND commerce_id>?)) ORDER BY " + at + ",commerce_id LIMIT ?)";
    }

    /** 盘口深度，两秒内的重复查询共用一次读库。盘口再厚，一次也只读价格最优的那些挂单。 */
    public MarketDepth marketDepth(int marketId, int itemConfigId, int currencyType, Deadline deadline) throws SQLException {
        var key = new DepthKey(marketId, itemConfigId, currencyType);
        return depths.get(key, () -> read(c -> new MarketDepth(depthSide(c, key, 1, "DESC"), depthSide(c, key, 2, "ASC"))), deadline);
    }
    private static List<MarketDepthLevel> depthSide(Connection c, DepthKey key, int side, String bestFirst) throws SQLException {
        try (var s = c.prepareStatement("SELECT unit_price,SUM(remaining) FROM (SELECT unit_price,quantity-filled_quantity AS remaining"
                + " FROM trade_commerce WHERE kind=4 AND side=? AND market_id=? AND item_config_id=? AND currency_type=? AND status=3"
                + " AND on_order_book=1 AND filled_quantity<quantity ORDER BY unit_price " + bestFirst + " LIMIT ?) AS best"
                + " GROUP BY unit_price ORDER BY unit_price " + bestFirst + " LIMIT ?")) {
            s.setQueryTimeout((int) (QuoteCache.LOAD_MS / 1000));
            bind(s, side, key.marketId(), key.itemConfigId(), key.currencyType(), DEPTH_ORDERS, DEPTH_LEVELS);
            try (var rs = s.executeQuery()) {
                List<MarketDepthLevel> levels = new ArrayList<>();
                while (rs.next())
                    levels.add(MarketDepthLevel.newBuilder().setUnitPrice(rs.getLong(1)).setQuantity(rs.getLong(2)).build());
                return List.copyOf(levels);
            }
        }
    }

    /** 合同推进一步无业务变化时仅更新下次复查调度键，不改业务版本、不重存全行，避免撞玩家并发乐观锁。 */
    public void rescheduleUnchanged(Connection c, long commerceId, long version, long nextCheckMs) throws SQLException {
        execute(c, "UPDATE trade_commerce SET updated_ms=? WHERE commerce_id=? AND version=?",
                nextCheckMs, commerceId, version);
    }

    /** 尽力唤醒若干份合同（子单收尾唤醒买卖两张母单、资产指令终结唤醒所属合同），只把晚于 nowMs 的调度键拉回现在，不改版本。 */
    public void wakeMany(Collection<Long> commerceIds, long nowMs, Deadline deadline) throws SQLException {
        var unique = new TreeSet<Long>(Long::compareUnsigned);
        for (Long id : commerceIds) {
            if (id != null && id != 0L) {
                unique.add(id);
            }
        }
        if (unique.isEmpty()) {
            return;
        }
        transaction(deadline, c -> {
            for (long cid : unique) {
                execute(c, "UPDATE trade_commerce SET updated_ms=? WHERE commerce_id=? AND status IN (1,3,4,6,8) AND updated_ms>?",
                        nowMs, cid, nowMs);
            }
            return null;
        });
    }
    /** 调度不改业务版本；点锁后复核观察版本，不覆盖其它 worker 刚推进的状态。 */
    public boolean defer(TradeCommerceRow observed, long until, Deadline deadline) throws SQLException {
        return transaction(deadline, c -> {
            var current = lock(c, observed.getCommerceId());
            if (current == null || current.getVersion() != observed.getVersion())
                return false;
            return execute(c, "UPDATE trade_commerce SET updated_ms=? WHERE commerce_id=? AND version=?",
                       until, current.getCommerceId(), current.getVersion()) == 1;
        });
    }
    /** 同 {@link #wakeMany}，只唤醒一份。 */
    public void wake(long commerceId, long nowMs, Deadline deadline) throws SQLException {
        wakeMany(List.of(commerceId), nowMs, deadline);
    }
    /** 只隔离自身已损坏或归属变更的合同，保留资产、待办与坏原件；不发补偿。 */
    public boolean quarantine(TradeCommerceRow observed, Deadline deadline) throws SQLException {
        return quarantine(observed, CommerceRules.MANUAL_REASON_CORRUPT, "合同数据损坏", 0L, deadline);
    }

    public boolean quarantine(TradeCommerceRow observed, String reason, String detail, long nowMs, Deadline deadline)
            throws SQLException {
        return transaction(deadline, c -> {
            var current = lock(c, observed.getCommerceId());
            if (current == null || current.getVersion() != observed.getVersion()
                || current.getStatus() == CommerceRules.MANUAL)
                return false;
            quarantineLocked(c, current, reason, detail, nowMs);
            return true;
        });
    }

    /** 在调用方已锁住合同行的事务里隔离。隔离后没有推进再来管它，所以先把还没扣到的托管扣款截止，不让它们在合同转人工之后才扣走。 */
    void quarantineLocked(Connection c, TradeCommerceRow current, String reason, String detail, long nowMs) throws SQLException {
        long at = nowMs > 0 ? nowMs : sqlNow(c);
        expireDebits(c, current.getCommerceId(), at);
        TradeCommerceWorkflow.Builder workflow;
        try {
            workflow = CommerceEngine.workflow(current);
        } catch (CommerceEngine.CorruptContract corrupted) {
            // workflow 解不开：原件一个字节不动，只改状态与由状态推出来的列
            execute(c, "UPDATE trade_commerce SET status=?,on_order_book=0,fill_settled_ms=0,updated_ms=?,version=version+1"
                + " WHERE commerce_id=? AND version=?", CommerceRules.MANUAL, at, current.getCommerceId(), current.getVersion());
            return;
        }
        var row = current.toBuilder();
        CommerceRules.markManual(row, workflow, reason, detail, at);
        save(c, row.setWorkflowProto(workflow.build().toByteString()).setUpdatedMs(at));
    }

    /** 锁拍品或市场互斥守卫行（与 acceptBid / match 统一锁序：先角色 → 再 guard → 再拍品 → 再出价）。 */
    public static void lockAuctionGuard(Connection c, long guardId) throws SQLException {
        execute(c, "INSERT IGNORE INTO trade_commerce_guard(guard_id) VALUES(?)", guardId);
        try (var s = c.prepareStatement("SELECT guard_id FROM trade_commerce_guard WHERE guard_id=? FOR UPDATE")) {
            s.setQueryTimeout(2);
            bind(s, guardId);
            try (var rs = s.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("交易守卫行锁定失败");
                }
            }
        }
    }

    /** 分页列所有处于人工隔离态（status=MANUAL）的合同，最早转人工的在前。不分工，列出全部片号只为走片号打头的索引。 */
    public List<TradeCommerceRow> listManual(long afterUpdatedMs, long afterCommerceId, int limit) throws SQLException {
        var shards = WorkShard.allShardsColumnFilter("work_shard");
        return list(shards.sql() + " AND status=? AND (updated_ms>? OR (updated_ms=? AND commerce_id>?)) ORDER BY updated_ms,commerce_id LIMIT ?",
            shards.argsThen(CommerceRules.MANUAL, afterUpdatedMs, afterUpdatedMs, afterCommerceId, Math.max(1, Math.min(500, limit))));
    }

    // ================================================================ 资产指令行：按完整主键读写；扫描只读本副本负责的分区

    /** 扫描语句写在 FROM 后面的来源，条件仍要写 {@code owned.sql()}。 */
    private String ownedOps(WorkShard.SqlFilter owned) {
        return owned.from(TradeTables.ASSET_OP, TradeTables.PARTITION_COLUMN, partitioned);
    }
    private static List<OpKey> opKeys(Connection c, String sql, Object... args) throws SQLException {
        try (var s = c.prepareStatement(sql)) {
            s.setQueryTimeout(2);
            bind(s, args);
            try (var rs = s.executeQuery()) {
                List<OpKey> keys = new ArrayList<>();
                while (rs.next()) keys.add(new OpKey(Long.parseUnsignedLong(rs.getString(1)), Long.parseUnsignedLong(rs.getString(2))));
                return keys;
            }
        }
    }
    /** 一条指令；没有这一行回 null。 */
    TradeAssetOpRow op(Connection c, OpKey key) throws SQLException {
        return firstOp(c, "SELECT " + OP_COLUMNS + " FROM trade_asset_op WHERE op_id=? AND player_id=?", key);
    }
    /** 同 {@link #op}，并锁住它。 */
    TradeAssetOpRow lockOp(Connection c, OpKey key) throws SQLException {
        return firstOp(c, "SELECT " + OP_COLUMNS + " FROM trade_asset_op WHERE op_id=? AND player_id=? FOR UPDATE", key);
    }
    private static TradeAssetOpRow firstOp(Connection c, String sql, OpKey key) throws SQLException {
        var rows = query(c, TradeAssetOpRow.getDefaultInstance(), sql, key.opId(), key.playerId());
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /**
     * 到期的未决指令，投过不足 {@value #FRESH_ATTEMPTS} 次的先取，有空位再补投过多次的：离线玩家的旧行到点就排在队首，
     * 不分开取的话，它们一多，刚建的托管就一直轮不到。
     */
    List<OpKey> pendingOps(long now, int limit, WorkShard.SqlFilter owned) throws SQLException {
        if (owned.isNone())
            return List.of();
        String due = "SELECT op_id,player_id FROM " + ownedOps(owned) + " WHERE " + owned.sql()
            + " AND status=1 AND next_attempt_ms<=? AND lease_until_ms<? AND attempts";
        String order = "? ORDER BY next_attempt_ms,op_id LIMIT ?";
        return read(c -> {
            var keys = new LinkedHashSet<>(opKeys(c, due + "<" + order, owned.argsThen(now, now, FRESH_ATTEMPTS, limit)));
            if (keys.size() < limit)
                keys.addAll(opKeys(c, due + ">=" + order, owned.argsThen(now, now, FRESH_ATTEMPTS, limit - keys.size())));
            return List.copyOf(keys);
        });
    }
    /** 一名玩家的未决指令，按扣、发两个流各自的序号先后；不看下次投递时刻，停放中的也在内。 */
    List<OpKey> pendingOpsOf(long player, int limit) throws SQLException {
        return read(c -> opKeys(c, "SELECT op_id,player_id FROM trade_asset_op WHERE player_id=? AND status=1"
            + " ORDER BY stream,stream_epoch,seq LIMIT ?", player, limit));
    }

    /**
     * 领取一条未决指令；已终结或别人的租约还没到期回 null。不看下次投递时刻：扫描只取到期的，落地唤醒则要能领停放中的行。
     * 旧租约的到期时刻先折进 last_send_ms：上一个领取人可能在租约之内发出过请求，却没来得及登记。
     */
    TradeAssetOpRow claimOp(OpKey key, long now, long leaseUntilMs, long token, Deadline deadline) throws SQLException {
        return transaction(deadline, c -> {
            var op = lockOp(c, key);
            if (op == null || op.getStatus() != OP_PENDING || op.getLeaseUntilMs() >= now)
                return null;
            var claimed = op.toBuilder().setLeaseUntilMs(leaseUntilMs).setLeaseToken(token).setUpdatedMs(now)
                .setLastSendMs(Math.max(op.getLastSendMs(), op.getLeaseUntilMs())).build();
            execute(c, "UPDATE trade_asset_op SET lease_until_ms=?,lease_token=?,last_send_ms=?,updated_ms=?"
                + " WHERE op_id=? AND player_id=? AND status=1",
                leaseUntilMs, token, claimed.getLastSendMs(), now, key.opId(), key.playerId());
            return claimed;
        });
    }
    /**
     * 这次没有结论：次数加一、还掉租约、排到 nextAttemptMs。{@code sent} = 请求可能真的发出去过，只有这时推进 last_send_ms；
     * {@code answer} 为 null（没有答复）记成 RETRY：last_outcome 停在 0 只能是 scene 真答过「不知道」、或这一行自己坏了（循环传缺省答复），
     * 人工终结与 {@link PendingClass#ALERT} 都靠它挑行。
     * false = 租约已被别人接管，这次的结果作废。
     */
    boolean rescheduleOp(TradeAssetOpRow op, long nextAttemptMs, long now, boolean sent, AssetOpResponse answer, Deadline deadline)
        throws SQLException {
        int outcome = answer == null ? AssetOutcome.ASSET_OUTCOME_RETRY_VALUE : answer.getOutcomeValue();
        int reason = op.getLastReason() == REASON_PARTIAL ? REASON_PARTIAL
            : answer == null ? 0 : answer.getPartial() ? REASON_PARTIAL : answer.getReason();
        return transaction(deadline, c -> execute(c, "UPDATE trade_asset_op SET attempts=attempts+1,lease_until_ms=0,next_attempt_ms=?,"
                + "last_outcome=?,last_reason=?,last_send_ms=?,updated_ms=? WHERE op_id=? AND player_id=? AND status=1 AND lease_token=?",
            nextAttemptMs, outcome, reason, sent ? Math.max(op.getLastSendMs(), now) : op.getLastSendMs(), now,
            op.getOpId(), op.getPlayerId(), op.getLeaseToken()) == 1);
    }
    /** 按玩家已落盘的账本终结；false = 已经被终结过。不比租约：结局是账本给的，谁写都一样。 */
    boolean finalizeOp(TradeAssetOpRow op, int status, int outcome, int reason, ByteString snapshot, long now, Deadline deadline)
        throws SQLException {
        return transaction(deadline, c -> execute(c, "UPDATE trade_asset_op SET status=?,durable=1,last_outcome=?,last_reason=?,"
                + "escrow_snapshot=?,receipt_ack_pending=?,lease_until_ms=0,next_attempt_ms=?,updated_ms=?"
                + " WHERE op_id=? AND player_id=? AND status=1",
            status, outcome, reason, snapshot, status == OP_APPLIED && !snapshot.isEmpty(), now, now, op.getOpId(), op.getPlayerId()) == 1);
    }
    /**
     * 人工终结（{@link TradeAssetOpFixMain}）。读到 seen 之后只要有人领过、发过或重排过这一行就落空，回 false：证据是按那一刻的行判的。
     * 比 attempts 是因为钟慢的副本发过请求也推不动 last_send_ms。不置 durable，对账分得清是账本自动证明的还是人判的。
     * 带回了原件的，和自动终结一样请 scene 释放那份收据：每名玩家的原件有总额上限，没人释放，几次之后他就再也托管不了东西。
     */
    boolean resolveOp(TradeAssetOpRow seen, int status, ByteString snapshot, String operator, String reason, long now, Deadline deadline)
        throws SQLException {
        return transaction(deadline, c -> execute(c, "UPDATE trade_asset_op SET status=?,escrow_snapshot=?,receipt_ack_pending=?,"
                + "resolved_by=?,resolve_reason=?,lease_until_ms=0,next_attempt_ms=?,updated_ms=?"
                + " WHERE op_id=? AND player_id=? AND status=1 AND lease_until_ms=? AND last_send_ms=? AND attempts=?",
            status, snapshot, status == OP_APPLIED && !snapshot.isEmpty(), operator, reason, now, now, seen.getOpId(), seen.getPlayerId(),
            seen.getLeaseUntilMs(), seen.getLastSendMs(), seen.getAttempts()) == 1);
    }
    /** 终结为「放弃」：已证实 scene 从没见过这条扣款，合同按没扣到处理。刻意不置 durable，对账分得清是 scene 答的还是放弃的。 */
    boolean abandonOp(TradeAssetOpRow op, long now, Deadline deadline) throws SQLException {
        return transaction(deadline, c -> execute(c, "UPDATE trade_asset_op SET status=6,lease_until_ms=0,next_attempt_ms=?,updated_ms=?"
                + " WHERE op_id=? AND player_id=? AND status=1 AND lease_token=?",
            now, now, op.getOpId(), op.getPlayerId(), op.getLeaseToken()) == 1);
    }
    /** 领了又不处理：只还租约，次数与时刻都不动。 */
    void releaseOp(TradeAssetOpRow op, long now, Deadline deadline) throws SQLException {
        transaction(deadline, c -> execute(c, "UPDATE trade_asset_op SET lease_until_ms=0,updated_ms=?"
            + " WHERE op_id=? AND player_id=? AND status=1 AND lease_token=?", now, op.getOpId(), op.getPlayerId(), op.getLeaseToken()));
    }

    /** 自动放弃的候选：建立早于 createdBefore 仍未决的托管扣款。官方商城的扣回腿不放弃，那是要追回的货。 */
    List<OpKey> abandonCandidates(long createdBefore, long afterOpId, int limit, WorkShard.SqlFilter owned) throws SQLException {
        return owned.isNone() ? List.of() : read(c -> opKeys(c, "SELECT op_id,player_id FROM " + ownedOps(owned) + " WHERE " + owned.sql()
            + " AND status=1 AND stream=3 AND tx_type<>? AND created_ms<? AND op_id>? ORDER BY op_id LIMIT ?",
            owned.argsThen(CommerceRules.TX_PAYMENT_REVERSAL, createdBefore, afterOpId, limit)));
    }
    /** 未决指令按流、按没终结的原因归类；只看到期次序最靠前的 {@value #PENDING_AGE_SCAN_ROWS} 条，没有行的组合不回。 */
    List<PendingGroup> pendingByClass() throws SQLException {
        return read(c -> {
            try (var s = c.prepareStatement("SELECT stream,pending_class,COUNT(*),MIN(created_ms) FROM (SELECT stream,created_ms,"
                    + PendingClass.sqlCase(AssetErrorTip.asset_error.kAssetPlayerNotHere_VALUE) + " AS pending_class FROM trade_asset_op"
                    + " WHERE status=1 ORDER BY next_attempt_ms,op_id LIMIT ?) head GROUP BY stream,pending_class")) {
                s.setQueryTimeout(3);
                bind(s, PENDING_AGE_SCAN_ROWS);
                try (var rs = s.executeQuery()) {
                    List<PendingGroup> groups = new ArrayList<>();
                    while (rs.next())
                        groups.add(new PendingGroup(rs.getInt(1), PendingClass.values()[rs.getInt(2)], rs.getLong(3), rs.getLong(4)));
                    return groups;
                }
            }
        });
    }
    /** 可以删的终态行，见 {@link #CLEANABLE_OP}。 */
    List<OpKey> terminalOps(long before, int limit, WorkShard.SqlFilter owned) throws SQLException {
        return owned.isNone() ? List.of() : read(c -> opKeys(c, "SELECT op_id,player_id FROM " + ownedOps(owned) + " WHERE " + owned.sql()
            + " AND " + CLEANABLE_OP + " ORDER BY op_id LIMIT ?", owned.argsThen(before, limit)));
    }
    /** 按主键删一条终态行，条件在同一条语句里再核一遍。 */
    boolean deleteTerminalOp(OpKey key, long before, Deadline deadline) throws SQLException {
        return transaction(deadline, c -> execute(c, "DELETE FROM trade_asset_op WHERE op_id=? AND player_id=? AND " + CLEANABLE_OP,
            key.opId(), key.playerId(), before) == 1);
    }

    /** 建立早于 createdBefore 仍未决的指令，最老的在前（运维排查用）。 */
    List<TradeAssetOpRow> stuckOps(long createdBefore, int limit) throws SQLException {
        return read(c -> query(c, TradeAssetOpRow.getDefaultInstance(), "SELECT " + OP_COLUMNS
            + " FROM trade_asset_op WHERE status=1 AND created_ms<? ORDER BY created_ms,op_id LIMIT ?", createdBefore, limit));
    }
    /** 只知道指令号时查完整主键；没有回 null。编号全局唯一靠发号器，真查出两行就是坏数据。 */
    OpKey opKey(Connection c, long opId) throws SQLException {
        var keys = opKeys(c, "SELECT op_id,player_id FROM trade_asset_op WHERE op_id=? LIMIT 2", opId);
        if (keys.size() > 1)
            throw new SQLException("duplicate trade asset op id " + Long.toUnsignedString(opId));
        return keys.isEmpty() ? null : keys.getFirst();
    }

    /** 收据还没请 scene 释放的已扣指令，人工终结的也在内。 */
    public List<TradeAssetOpRow> ackDue(long after, int limit, WorkShard.SqlFilter owned) throws SQLException {
        return owned.isNone() ? List.of() : read(c -> query(c, TradeAssetOpRow.getDefaultInstance(), "SELECT " + OP_COLUMNS + " FROM "
            + ownedOps(owned) + " WHERE " + owned.sql() + " AND receipt_ack_pending=1 AND status=2 AND op_id>? ORDER BY op_id LIMIT ?",
            owned.argsThen(after, limit)));
    }
    void ackDone(OpKey key, Deadline deadline) throws SQLException {
        transaction(deadline, c -> execute(c, "UPDATE trade_asset_op SET receipt_ack_pending=0"
            + " WHERE op_id=? AND player_id=? AND status=2", key.opId(), key.playerId()));
    }

    // 一张合同的指令散在双方玩家的分区里：先查出主键，再按 op_id 升序逐行点锁、点改，与投递、终结的加锁次序一致。
    private List<TradeAssetOpRow> lockCommerceOps(Connection c, long commerceId) throws SQLException {
        List<TradeAssetOpRow> locked = new ArrayList<>();
        for (var key : opKeys(c, "SELECT op_id,player_id FROM trade_asset_op WHERE ref_kind=2 AND ref_id=? ORDER BY op_id", commerceId)) {
            var op = lockOp(c, key);
            if (op != null)
                locked.add(op);
        }
        return locked;
    }
    /** 合同到终局：它名下的指令不再有人读，到了保留期就可以清。 */
    public void markConsumed(Connection c, long commerceId) throws SQLException {
        for (var op : lockCommerceOps(c, commerceId))
            if (!op.getBusinessConsumed())
                execute(c, "UPDATE trade_asset_op SET business_consumed=1 WHERE op_id=? AND player_id=?", op.getOpId(), op.getPlayerId());
    }
    /** 让合同名下还没扣到的托管扣款现在就到截止：投递改发中止，扣到了的照旧。 */
    public void expireDebits(Connection c, long commerceId, long now) throws SQLException {
        for (var op : lockCommerceOps(c, commerceId))
            if (op.getStream() == 3 && op.getStatus() == OP_PENDING)
                execute(c, "UPDATE trade_asset_op SET deadline_ms=? WHERE op_id=? AND player_id=?", now, op.getOpId(), op.getPlayerId());
    }
    public TradeCommerceRow save(Connection c, TradeCommerceRow.Builder row) throws SQLException {
        withDerivedColumns(row);
        long version = row.getVersion();
        row.setVersion(version + 1);
        List<String> sets = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        for (var f : row.getDescriptorForType().getFields()) {
            if (f.getName().equals("commerce_id"))
                continue;
            sets.add(f.getName() + "=?");
            values.add(row.getField(f));
        }
        values.add(row.getCommerceId());
        values.add(version);
        if (execute(c, "UPDATE trade_commerce SET " + String.join(",", sets) + " WHERE commerce_id=? AND version=?",
                values.toArray())
            != 1)
            throw new SQLException("交易合同版本变化");
        return row.build();
    }
    public static long sqlNow(Connection c) throws SQLException {
        try (var s = c.createStatement()) {
            s.setQueryTimeout(2);
            try (var rs = s.executeQuery("SELECT CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED)")) {
                if (!rs.next())
                    throw new SQLException("交易时钟不可用");
                return rs.getLong(1);
            }
        }
    }
    /** 给每名玩家的扣、发两个流各备一行序号。行永不删，绝大多数时候已经在，不开事务；并发首插由主键裁决。 */
    public void ensureSeqs(Deadline deadline, long... players) throws SQLException {
        active(deadline);
        var ids = new TreeSet<Long>(Long::compareUnsigned);
        for (long player : players) if (player != 0) ids.add(player);
        boolean ready = read(c -> {
            for (long player : ids)
                if (queryInt(c, "SELECT COUNT(*) FROM trade_player_op_seq WHERE player_id=? AND stream IN (3,4)", player) < 2)
                    return false;
            return true;
        });
        if (ready)
            return;
        transaction(deadline, c -> {
            long now = sqlNow(c);
            for (long player : ids)
                for (int stream : new int[] {3, 4})
                    execute(c,
                        "INSERT IGNORE INTO trade_player_op_seq(player_id,stream,next_seq,epoch,updated_ms) "
                            + "VALUES(?,?,1,?,?)",
                        player, stream, now, now);
            return null;
        });
    }
    public void enqueue(Connection c, TradeAssetOpRow.Builder op) throws SQLException {
        long seq, epoch;
        try (var s = c.prepareStatement(
                 "SELECT next_seq,epoch FROM trade_player_op_seq WHERE player_id=? AND stream=? FOR UPDATE")) {
            s.setQueryTimeout(2);
            bind(s, op.getPlayerId(), op.getStream());
            try (var rs = s.executeQuery()) {
                if (!rs.next())
                    throw new SQLException("交易seq未预建");
                seq = Long.parseUnsignedLong(rs.getString(1));
                epoch = Long.parseUnsignedLong(rs.getString(2));
            }
        }
        if (seq == 0 || seq == -1 || epoch == 0)
            throw new SQLException("交易seq耗尽或损坏");
        try (var s = c.prepareStatement("SELECT COUNT(*),COALESCE(MIN(seq),0) FROM trade_asset_op WHERE player_id=? "
                 + "AND stream=? AND stream_epoch=? AND status=1")) {
            s.setQueryTimeout(2);
            bind(s, op.getPlayerId(), op.getStream(), epoch);
            try (var rs = s.executeQuery()) {
                rs.next();
                long first = Long.parseUnsignedLong(rs.getString(2));
                if (rs.getInt(1) >= AssetLedgerRules.MAX_PENDING
                    || first != 0 && Long.compareUnsigned(seq - first, AssetLedgerRules.MAX_SPAN) >= 0)
                    throw new PendingBackpressure();
            }
        }
        execute(c, "UPDATE trade_player_op_seq SET next_seq=?,updated_ms=? WHERE player_id=? AND stream=?", seq + 1,
            op.getCreatedMs(), op.getPlayerId(), op.getStream());
        op.setSeq(seq).setStreamEpoch(epoch).setLastSendMs(Math.max(op.getLastSendMs(), op.getCreatedMs()));
        insert(c, "trade_asset_op", op.build());
    }
}
