package com.game.friend.store;

import com.game.common.deadline.Deadline;
import com.game.common.workshard.WorkShard;
import com.game.discovery.sql.AuthorityJdbc;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link FriendStore} 的 MySQL 实现（语句与锁序逐条对齐 mmorpg friend_repo.go / block_repo.go，编号见 friend-spec.md §1.5）。
 *
 * <p><b>守卫事务骨架</b>（Add / Accept / Remove / Block 共用，{@link #guardedWrite}）：
 * <ol>
 *   <li>守卫事务外、独立 RC 事务：按玩家号无符号升序给双方补容量行（{@link #ensureCapacityRows}：权威边数 COUNT + INSERT，绝不猜 0；已有行只持锁，不再执行无效更新；
 *       缺行并发创建的 1062 回滚后重读；系统补行 1213 按原预算重跑，至多 3 遍）——并入守卫事务会与别的事务互持新插行、抢同一接收者的行，形成插入意向锁死锁；</li>
 *   <li>客户端绑定视图在每个事务首先按 unsigned 升序锁双方 player 行，核原账号、原修订、未冻结；随后 READ COMMITTED
 *       事务按升序 {@code SELECT friend_count ... FOR UPDATE} 锁双方容量行（守卫）。系统入口不带会话、保留原容量锁首位。缺行（被回收）
 *       绝不当 0 继续：回滚、回到第 1 步重补，至多 3 遍，用尽 fail-closed；</li>
 *   <li>守卫之后只用完整主键的等值点查 / 点更新（不用 OR / IN / 前缀范围：真库上会扫二级索引、锁到别的玩家对上）；</li>
 *   <li>业务拒绝回滚、成功提交；体内任何错误原样上抛、不重试（一次 1213 就是一次 1003）。没走到提交 / 回滚的事务（含 {@link Error}）
 *       在还原自动提交<b>之前</b>回滚——把自动提交切回 true 会隐式提交一个半截的事务。</li>
 * </ol>
 * 「任何会让 pending 计数增加的写路径都必须先持有对应玩家的守卫行」——出站 / 入站计数因此可以用普通读（RC 下每条语句新快照）。
 *
 * <p><b>请求预算</b>（spec §7.3）：每条语句的查询超时 = min(配置上限, 剩余预算向上取整到秒)；预算用完不再取连接、不再发语句、
 * 不再重试，守卫事务在提交前再查一次（过了就回滚）——gate 已经判超时、客户端看到失败的请求，不会在之后落库（否则重试撞「已申请」）。
 * Reject / Unblock 的单条写与删角清理同样放进显式事务、提交前查预算（{@link #writeTransaction}）：查询超时只能按秒向上取整，自动提交的语句
 * 在锁等待里可以越过截止近 1 s 才自行提交，那时 gate 可能已放行同一会话的下一条（mmorpg client-request-ordering.md §6.1）。
 * 事务外补容量行（INSERT，从不覆盖已有行，之后的每个写者都先核容量行）独立提交；客户端视图先在独立事务验证 P，系统入口仍按玩家独立提交。
 *
 * <p>玩家号按无符号 64 位：绑定参数用 {@link #uid}，读回用 {@link #readUid}，排序用 {@link Long#compareUnsigned}。
 * 连接池须是会话级 READ COMMITTED（自动提交语句不经事务，隔离级别来自会话），{@code innodb_lock_wait_timeout} 设短。
 * 线程安全；全部方法阻塞。
 */
public final class JdbcFriendStore implements FriendStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcFriendStore.class);

    static final int STATUS_PENDING = 1;
    static final int STATUS_ACCEPTED = 2;
    static final int STATUS_REJECTED = 3;
    static final int CAPACITY_GUARD_MAX_ATTEMPTS = 3;
    static final int ENSURE_DEADLOCK_MAX_ATTEMPTS = 3;
    static final int MYSQL_DEADLOCK = 1213;
    private static final int MYSQL_DUPLICATE_KEY = 1062;

    // S1 / S2：补容量行（事务外）
    static final String COUNT_FRIENDS = "SELECT COUNT(*) FROM friend WHERE player_id = ?";
    static final String ENSURE_CAPACITY = "INSERT INTO friend_capacity (player_id, friend_count, created_ms) VALUES (?, ?, ?)";
    // S3：守卫
    static final String LOCK_CAPACITY = "SELECT friend_count FROM friend_capacity WHERE player_id = ? FOR UPDATE";
    // S4 / S5 / S6：守卫之后的主键点锁
    static final String LOCK_BLOCK = "SELECT 1 FROM friend_block WHERE player_id = ? AND blocked_player_id = ? FOR UPDATE";
    static final String LOCK_EDGE = "SELECT 1 FROM friend WHERE player_id = ? AND friend_player_id = ? FOR UPDATE";
    static final String LOCK_REQUEST = "SELECT status, request_id, request_time_ms FROM friend_request WHERE from_player_id = ? AND to_player_id = ? FOR UPDATE";
    // S7 / S8：出站 / 入站待处理计数（事务内普通读）
    static final String COUNT_OUTGOING = "SELECT COUNT(*) FROM friend_request WHERE from_player_id = ? AND status = ?";
    static final String COUNT_INCOMING = "SELECT COUNT(*) FROM friend_request WHERE to_player_id = ? AND status = ?";
    // S9：申请 upsert（VALUES() 为 TiDB 可移植）
    static final String UPSERT_REQUEST = "INSERT INTO friend_request (from_player_id, to_player_id, request_time_ms, status, updated_ms, request_id, work_shard)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE request_id = VALUES(request_id), status = VALUES(status),"
            + " request_time_ms = VALUES(request_time_ms), updated_ms = VALUES(updated_ms)";
    // 非锁定定位只用于取得守卫的玩家对；请求身份必须在守卫内再按完整主键复核。非唯一索引读两条，碰撞即拒绝。
    static final String FIND_REQUEST = "SELECT from_player_id, to_player_id, status, request_id, request_time_ms"
            + " FROM friend_request WHERE request_id = ? LIMIT 2";
    static final String UPDATE_REQUEST_GENERATION_STATUS = "UPDATE friend_request SET status = ?, updated_ms = ?"
            + " WHERE from_player_id = ? AND to_player_id = ? AND request_id = ? AND status = ?";
    static final String BACKFILL_REQUEST_ID = "UPDATE friend_request SET request_id = ?"
            + " WHERE from_player_id = ? AND to_player_id = ? AND request_id = 0 AND status = ?";
    // S11 / S12 / S15 / S22：带 updated_ms 的状态 CAS
    static final String UPDATE_REQUEST_STATUS = "UPDATE friend_request SET status = ?, updated_ms = ?"
            + " WHERE from_player_id = ? AND to_player_id = ? AND status = ?";
    // S13 / S14：插边与加计数
    static final String INSERT_EDGE = "INSERT IGNORE INTO friend (player_id, friend_player_id, since_ms) VALUES (?, ?, ?)";
    static final String INCREMENT_COUNT = "UPDATE friend_capacity SET friend_count = friend_count + 1 WHERE player_id = ?";
    // S16：删除的事务外前置（普通读，没有锁，允许 OR）
    static final String EDGE_EXISTS_EITHER = "SELECT 1 FROM friend WHERE (player_id = ? AND friend_player_id = ?)"
            + " OR (player_id = ? AND friend_player_id = ?) LIMIT 1";
    // S17 / S18：删边与减计数（减计数刷新 created_ms：防「陈旧 ensure 把回收后的计数写大 1」）
    static final String DELETE_EDGE = "DELETE FROM friend WHERE player_id = ? AND friend_player_id = ?";
    static final String DECREMENT_COUNT = "UPDATE friend_capacity SET friend_count = friend_count - 1, created_ms = ?"
            + " WHERE player_id = ? AND friend_count > 0";
    // S19 / S20 / S21 / S23：黑名单
    static final String BLOCK_QUOTA = "SELECT COUNT(*), COUNT(CASE WHEN blocked_player_id = ? THEN 1 END)"
            + " FROM friend_block WHERE player_id = ?";
    static final String COUNT_BLOCKS = "SELECT COUNT(*) FROM friend_block WHERE player_id = ?";
    static final String INSERT_BLOCK = "INSERT INTO friend_block (player_id, blocked_player_id, since_ms) VALUES (?, ?, ?)"
            + " ON DUPLICATE KEY UPDATE player_id = player_id";
    static final String DELETE_BLOCK = "DELETE FROM friend_block WHERE player_id = ? AND blocked_player_id = ?";
    // S24 / S25 / S26：列表读（ORDER BY 与索引同序：不引入 filesort，截断结果确定）
    static final String LIST_FRIENDS = "SELECT friend_player_id, since_ms FROM friend WHERE player_id = ?"
            + " ORDER BY friend_player_id LIMIT ?";
    static final String LIST_PENDING = "SELECT from_player_id, to_player_id, request_time_ms, status, request_id FROM friend_request"
            + " WHERE to_player_id = ? AND status = ? ORDER BY from_player_id LIMIT ?";
    static final String LIST_BLOCKS = "SELECT blocked_player_id, since_ms FROM friend_block WHERE player_id = ?"
            + " ORDER BY blocked_player_id LIMIT ?";
    // 服务间关系校验：按完整主键点查，不经有上限的列表读
    static final String BLOCK_EXISTS = "SELECT 1 FROM friend_block WHERE player_id = ? AND blocked_player_id = ?";
    static final String EDGE_SINCE = "SELECT since_ms FROM friend WHERE player_id = ? AND friend_player_id = ?";
    // 删角清理：清单是普通读（角色行已删，涉及他的写事务都先锁他的角色行，此后没有人能给他新增关系），删一律完整主键点操作
    static final String COUNT_ROLE = "SELECT COUNT(*) FROM player WHERE player_id = ?";
    static final String PURGE_FRIENDS = "SELECT friend_player_id AS peer FROM friend WHERE player_id = ?"
            + " UNION SELECT player_id AS peer FROM friend WHERE friend_player_id = ? ORDER BY peer LIMIT ?";
    static final String PURGE_REQUESTS = "SELECT from_player_id, to_player_id FROM friend_request WHERE from_player_id = ?"
            + " UNION ALL SELECT from_player_id, to_player_id FROM friend_request WHERE to_player_id = ? LIMIT ?";
    static final String DELETE_REQUEST = "DELETE FROM friend_request WHERE from_player_id = ? AND to_player_id = ?";
    static final String PURGE_BLOCKS = "SELECT player_id, blocked_player_id FROM friend_block WHERE player_id = ?"
            + " UNION ALL SELECT player_id, blocked_player_id FROM friend_block WHERE blocked_player_id = ? LIMIT ?";
    static final String DELETE_CAPACITY = "DELETE FROM friend_capacity WHERE player_id = ?";
    /** 删角清理一个事务至多几条写语句。 */
    static final int PURGE_BATCH_STATEMENTS = 200;
    /** 一名好友 5 条语句：点锁容量行、删两个方向的边、双方各减一次好友数。 */
    static final int PURGE_FRIENDS_PER_BATCH = PURGE_BATCH_STATEMENTS / 5;

    /** 事件回调（指标）：守卫缺行、补行死锁/并发创建重试、计数下溢被拦。 */
    public interface Events {
        void guardRetry(String kind);

        void countUnderflow();

        Events NONE = new Events() {
            @Override
            public void guardRetry(String kind) {
            }

            @Override
            public void countUnderflow() {
            }
        };
    }

    private final DataSource dataSource;
    private final FriendLimits limits;
    private final LongSupplier nowMs;
    private final LongSupplier requestIds;
    private final int queryTimeoutCapSeconds;
    private final Events events;
    /** null 仅用于显式系统/维护入口；客户端服务只使用 forActor 的不可变请求视图。 */
    private final FriendActor actor;
    /** 测试缝：补完容量行、开守卫事务之前调用（模拟回收在这个窗口删掉容量行）。 */
    private volatile Runnable afterEnsure = () -> { };

    /**
     * @param queryTimeoutCapSeconds 每条语句查询超时的上限（秒）；实际取它与剩余预算（向上取整）的较小者
     */
    public JdbcFriendStore(DataSource dataSource, FriendLimits limits, LongSupplier nowMs, int queryTimeoutCapSeconds,
                           Events events, LongSupplier requestIds) {
        this(dataSource, limits, nowMs, queryTimeoutCapSeconds, events, requestIds, null);
    }

    private JdbcFriendStore(DataSource dataSource, FriendLimits limits, LongSupplier nowMs, int queryTimeoutCapSeconds,
                            Events events, LongSupplier requestIds, FriendActor actor) {
        this.requestIds = requestIds;
        this.dataSource = dataSource;
        this.limits = limits;
        this.nowMs = nowMs;
        this.queryTimeoutCapSeconds = queryTimeoutCapSeconds;
        this.events = events;
        this.actor = actor;
    }

    @Override
    public FriendStore forActor(long playerId, String originalAccount, long originalRevision) {
        return new JdbcFriendStore(dataSource, limits, nowMs, queryTimeoutCapSeconds, events, requestIds,
                new FriendActor(playerId, originalAccount, originalRevision));
    }

    private void requireActor(long playerId) {
        if (actor != null) actor.requirePlayer(playerId);
    }

    void afterEnsureForTest(Runnable hook) {
        this.afterEnsure = hook;
    }

    /** 一次请求里的一条连接：语句都带着请求预算。 */
    private record Db(Connection c, Deadline deadline) {
    }

    // ================================================================ 写路径

    private record RequestRow(long from, long to, int status, long requestId, long requestTimeMs) { }

    private record AddAttempt(AddOutcome outcome, boolean needsId) { }

    private record BackfillAttempt(PendingRequest row, boolean needsId) { }

    @Override
    public AddOutcome addRequest(long from, long to, Deadline deadline) {
        requireActor(from);
        long candidate = 0;
        for (;;) {
            final long allocated = candidate;
            AddAttempt attempt = guardedWrite(from, to, deadline, (db, counts, now) -> {
                if (blockedEitherWay(db, from, to)) {
                    return rollback(new AddAttempt(new AddOutcome(AddResult.BLOCKED, 0, false), false));
                }
                if (exists(db, LOCK_EDGE, from, to) || exists(db, LOCK_EDGE, to, from)) {
                    return rollback(new AddAttempt(new AddOutcome(AddResult.ALREADY_FRIENDS, 0, false), false));
                }
                RequestRow current = lockedRequest(db, from, to);
                if (current != null && current.status() == STATUS_PENDING) {
                    if (current.requestId() != 0) {
                        return commit(new AddAttempt(new AddOutcome(AddResult.OK, current.requestId(), false), false));
                    }
                    if (allocated == 0) {
                        return rollback(new AddAttempt(null, true));
                    }
                    backfillRequestId(db, allocated, from, to);
                    return commit(new AddAttempt(new AddOutcome(AddResult.OK, allocated, false), false));
                }
                AddResult rejection = null;
                if (limits.maxPendingRequests() > 0 && count(db, COUNT_OUTGOING, uid(from), STATUS_PENDING)
                        >= limits.maxPendingRequests()) {
                    rejection = AddResult.TOO_MANY_PENDING;
                } else if (limits.maxIncomingRequests() > 0 && count(db, COUNT_INCOMING, uid(to), STATUS_PENDING)
                        >= limits.maxIncomingRequests()) {
                    rejection = AddResult.TARGET_INBOX_FULL;
                } else if (limits.maxFriends() > 0 && counts.get(from) >= limits.maxFriends()) {
                    rejection = AddResult.SENDER_FULL;
                } else if (limits.maxFriends() > 0 && counts.get(to) >= limits.maxFriends()) {
                    rejection = AddResult.RECEIVER_FULL;
                }
                if (rejection != null) {
                    return rollback(new AddAttempt(new AddOutcome(rejection, 0, false), false));
                }
                if (allocated == 0) {
                    return rollback(new AddAttempt(null, true));
                }
                update(db, UPSERT_REQUEST, uid(from), uid(to), now, STATUS_PENDING, now, uid(allocated), WorkShard.shardOf(from));
                return commit(new AddAttempt(new AddOutcome(AddResult.OK, allocated, true), false));
            });
            if (!attempt.needsId()) {
                return attempt.outcome();
            }
            // 纯判定事务已回滚、全部锁已释放；号源将来即便需远程领段，也不把网络 I/O 留在锁内。
            candidate = nextRequestId(deadline);
        }
    }

    @Override
    public AcceptOutcome accept(long requestId, long me, long fromHint, Deadline deadline) {
        requireActor(me);
        RequestRow located = findRequest(requestId, me, deadline);
        if (located == null) {
            return new AcceptOutcome(AcceptResult.NO_PENDING, 0, false);
        }
        return guardedWrite(located.from(), me, deadline, (db, counts, now) -> {
            RequestRow current = lockedRequest(db, located.from(), me);
            if (current == null || current.requestId() != requestId) {
                return rollback(new AcceptOutcome(AcceptResult.NO_PENDING, located.from(), false));
            }
            if (current.status() != STATUS_PENDING) {
                return current.status() == STATUS_ACCEPTED
                        ? commit(new AcceptOutcome(AcceptResult.OK, current.from(), false))
                        : rollback(new AcceptOutcome(AcceptResult.NO_PENDING, current.from(), false));
            }
            if (blockedEitherWay(db, current.from(), me)) {
                return rollback(new AcceptOutcome(AcceptResult.BLOCKED, current.from(), false));
            }
            if (limits.maxFriends() > 0 && counts.get(current.from()) >= limits.maxFriends()) {
                return rollback(new AcceptOutcome(AcceptResult.SENDER_FULL, current.from(), false));
            }
            if (limits.maxFriends() > 0 && counts.get(me) >= limits.maxFriends()) {
                return rollback(new AcceptOutcome(AcceptResult.ACCEPTOR_FULL, current.from(), false));
            }
            if (update(db, UPDATE_REQUEST_GENERATION_STATUS, STATUS_ACCEPTED, now, uid(current.from()), uid(me),
                    uid(requestId), STATUS_PENDING) != 1) {
                return rollback(new AcceptOutcome(AcceptResult.NO_PENDING, current.from(), false));
            }
            update(db, UPDATE_REQUEST_STATUS, STATUS_ACCEPTED, now, uid(me), uid(current.from()), STATUS_PENDING);
            insertEdge(db, current.from(), me, now);
            insertEdge(db, me, current.from(), now);
            return commit(new AcceptOutcome(AcceptResult.OK, current.from(), true));
        });
    }

    @Override
    public RejectOutcome reject(long requestId, long me, long fromHint, Deadline deadline) {
        requireActor(me);
        RequestRow located = findRequest(requestId, me, deadline);
        if (located == null) {
            return new RejectOutcome(RejectResult.NO_PENDING, 0, false);
        }
        int rows = singleStatementWrite(me, located.from(), deadline, "拒绝申请", UPDATE_REQUEST_GENERATION_STATUS, STATUS_REJECTED, nowMs.getAsLong(),
                uid(located.from()), uid(me), uid(requestId), STATUS_PENDING);
        if (rows == 1) {
            return new RejectOutcome(RejectResult.OK, located.from(), true);
        }
        // 同一代次已拒绝可以重放成功；已同意或旧 ID 已轮换则拒绝，绝不触碰新代次。
        RequestRow current = findRequest(requestId, me, deadline);
        return new RejectOutcome(current != null && current.status() == STATUS_REJECTED ? RejectResult.OK : RejectResult.NO_PENDING,
                located.from(), false);
    }

    private void backfillRequestId(Db db, long id, long from, long to) throws SQLException {
        if (update(db, BACKFILL_REQUEST_ID, uid(id), uid(from), uid(to), STATUS_PENDING) != 1) {
            throw new SQLException("守卫内旧申请补号未更新恰好一行");
        }
    }

    private long nextRequestId(Deadline deadline) {
        requireBudget(deadline, "申请发号");
        long id = requestIds.getAsLong();
        if (id == 0) {
            throw new FriendStoreException("申请发号器不可用，不使用零 ID");
        }
        return id;
    }

    private RequestRow findRequest(long requestId, long me, Deadline deadline) {
        if (requestId == 0 || me == 0) {
            return null;
        }
        List<RequestRow> rows = query(deadline, FIND_REQUEST,
                rs -> new RequestRow(readUid(rs, 1), readUid(rs, 2), rs.getInt(3), readUid(rs, 4), rs.getLong(5)),
                uid(requestId));
        if (rows.size() > 1) {
            throw new FriendStoreException("好友申请 ID 重复，拒绝处理");
        }
        if (rows.isEmpty()) {
            return null;
        }
        RequestRow row = rows.get(0);
        return row.to() == me && row.from() != me ? row : null;
    }

    @Override
    public RemoveResult remove(long me, long target, Deadline deadline) {
        requireActor(me);
        if (me == target) {
            if (actor != null) query(deadline, "SELECT 1", rs -> 1);
            return RemoveResult.NOT_FRIENDS;
        }
        checkPair(me, target);
        // 事务外前置（还没有守卫，不许锁定读）：漏判只可能发生在边恰在此刻由 Accept 提交，等价于删除发生在成为好友之前
        if (!autocommitExists(deadline, EDGE_EXISTS_EITHER, uid(me), uid(target), uid(target), uid(me))) {
            return RemoveResult.NOT_FRIENDS;
        }
        return guardedWrite(me, target, deadline, (db, counts, now) -> commit(deleteFriendEdges(db, me, target, now)
                ? RemoveResult.REMOVED : RemoveResult.NOT_FRIENDS));
    }

    @Override
    public BlockOutcome block(long me, long target, Deadline deadline) {
        requireActor(me);
        checkPair(me, target);
        if (limits.maxBlocks() > 0) {
            // 事务外快速判满（不补容量行）；已拉黑过的目标不按名额拒：重复拉黑幂等成功，还要靠下面收敛残留
            long[] quota = autocommitBlockQuota(deadline, target, me);
            if (quota[1] == 0 && quota[0] >= limits.maxBlocks()) {
                return new BlockOutcome(BlockResult.BLOCK_LIST_FULL, false, false);
            }
        }
        return guardedWrite(me, target, deadline, (db, counts, now) -> {
            // 单向判定：「A 拉黑了 B」不能让「B 拉黑 A」被当成重复而不写
            boolean already = exists(db, LOCK_BLOCK, me, target);
            if (!already) {
                if (limits.maxBlocks() > 0 && count(db, COUNT_BLOCKS, uid(me)) >= limits.maxBlocks()) {
                    return rollback(new BlockOutcome(BlockResult.BLOCK_LIST_FULL, false, false));
                }
                // ODKU 而非 INSERT IGNORE：这一行可能是 Unblock 刚删、未 purge 的记录，S→X 升级会与排队的 Unblock 互等成 1213
                update(db, INSERT_BLOCK, uid(me), uid(target), now);
            }
            // 已拉黑也照样执行：收敛历史残留
            boolean edgeRemoved = deleteFriendEdges(db, me, target, now);
            // 两个方向各一条，不许合成 OR（会走 status 前缀扫全服待处理行）
            boolean sentRequestRejected =
                    update(db, UPDATE_REQUEST_STATUS, STATUS_REJECTED, now, uid(me), uid(target), STATUS_PENDING) > 0;
            update(db, UPDATE_REQUEST_STATUS, STATUS_REJECTED, now, uid(target), uid(me), STATUS_PENDING);
            return commit(new BlockOutcome(BlockResult.OK, edgeRemoved, sentRequestRejected));
        });
    }

    @Override
    public void unblock(long me, long target, Deadline deadline) {
        requireActor(me);
        checkPair(me, target);
        singleStatementWrite(me, target, deadline, "解除拉黑", DELETE_BLOCK, uid(me), uid(target));
    }

    /**
     * 一个事务清一张表的一批，顺序是好友边 → 申请 → 拉黑 → 他的容量行（与 mmorpg role_fence_purge.go 同序）。
     * 锁序照写路径：先按玩家号升序点锁他与这批好友的容量行（缺行不管），再动边——不先锁的话，带 {@code friend_count > 0} 条件的减计数
     * 会在 TiDB 上与别人的守卫点锁各持一半。申请与拉黑没有计数要改，不锁对端的容量行；对端也正好在删角时两边按同一主键序删，不会互等。
     */
    @Override
    public boolean purgeRemovedRole(long playerId, Deadline deadline) {
        if (actor != null || playerId == 0) {
            throw new IllegalArgumentException("Role purge needs the system store and a non-zero player id");
        }
        return writeTransaction(deadline, "role purge ", db -> {
            if (count(db, COUNT_ROLE, uid(playerId)) != 0) {
                throw new FriendStoreException("Role row still exists, refusing to purge its friend data");
            }
            List<Long> friends = new ArrayList<>();
            try (PreparedStatement ps = prepare(db, PURGE_FRIENDS, uid(playerId), uid(playerId), PURGE_FRIENDS_PER_BATCH);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) friends.add(readUid(rs, 1));
            }
            if (!friends.isEmpty()) {
                List<Long> guards = new ArrayList<>(friends);
                guards.add(playerId);
                guards.sort(Long::compareUnsigned);
                for (long id : guards) {
                    try (PreparedStatement ps = prepare(db, LOCK_CAPACITY, uid(id)); ResultSet rs = ps.executeQuery()) {
                        rs.next();
                    }
                }
                long now = nowMs.getAsLong();
                for (long friend : friends) deleteFriendEdges(db, playerId, friend, now);
                return false;
            }
            if (purgeRelations(db, PURGE_REQUESTS, DELETE_REQUEST, playerId)
                    || purgeRelations(db, PURGE_BLOCKS, DELETE_BLOCK, playerId)) {
                return false;
            }
            update(db, DELETE_CAPACITY, uid(playerId));
            return true;
        });
    }

    /** 读出他在任一侧的一批关系行，按完整主键升序逐行点删；回这一批有没有删。 */
    private boolean purgeRelations(Db db, String list, String delete, long playerId) throws SQLException {
        List<long[]> keys = new ArrayList<>();
        try (PreparedStatement ps = prepare(db, list, uid(playerId), uid(playerId), PURGE_BATCH_STATEMENTS);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) keys.add(new long[] {readUid(rs, 1), readUid(rs, 2)});
        }
        keys.sort((a, b) -> a[0] == b[0] ? Long.compareUnsigned(a[1], b[1]) : Long.compareUnsigned(a[0], b[0]));
        for (long[] key : keys) update(db, delete, uid(key[0]), uid(key[1]));
        return !keys.isEmpty();
    }

    // ================================================================ 读

    @Override
    public List<FriendEdge> friends(long me, int limit, Deadline deadline) {
        requireActor(me);
        return query(deadline, LIST_FRIENDS, rs -> new FriendEdge(readUid(rs, 1), rs.getLong(2)), uid(me), limit);
    }

    @Override
    public List<PendingRequest> pendingRequests(long me, int limit, Deadline deadline) {
        requireActor(me);
        List<PendingRequest> rows = readPending(me, limit, deadline);
        boolean migrated = false;
        // 列表游标已关闭再补号；补号会跨多个事务，完成后必须整页重新读，不能拼接不同提交点的状态。
        for (PendingRequest row : rows) {
            if (row.requestId() == 0) {
                backfillRequest(row.fromPlayerId(), me, deadline);
                migrated = true;
            }
        }
        if (migrated) {
            rows = readPending(me, limit, deadline);
        }
        if (rows.stream().anyMatch(row -> row.requestId() == 0)) {
            throw new FriendStoreException("补号后仍出现零 ID 待处理申请，拒绝返回混合版本列表");
        }
        return rows;
    }

    private List<PendingRequest> readPending(long me, int limit, Deadline deadline) {
        return query(deadline, LIST_PENDING,
                rs -> new PendingRequest(readUid(rs, 1), readUid(rs, 2), rs.getLong(3), rs.getInt(4), readUid(rs, 5)),
                uid(me), STATUS_PENDING, limit);
    }

    private PendingRequest backfillRequest(long from, long to, Deadline deadline) {
        long candidate = 0;
        for (;;) {
            final long allocated = candidate;
            BackfillAttempt attempt = guardedWrite(from, to, deadline, (db, counts, now) -> {
                RequestRow row = lockedRequest(db, from, to);
                if (row == null || row.status() != STATUS_PENDING) {
                    return rollback(new BackfillAttempt(null, false));
                }
                if (row.requestId() == 0 && allocated == 0) {
                    return rollback(new BackfillAttempt(null, true));
                }
                long id = row.requestId();
                if (id == 0) {
                    backfillRequestId(db, allocated, from, to);
                    id = allocated;
                }
                return commit(new BackfillAttempt(new PendingRequest(from, to, row.requestTimeMs(), STATUS_PENDING, id), false));
            });
            if (!attempt.needsId()) {
                return attempt.row();
            }
            candidate = nextRequestId(deadline);
        }
    }

    @Override
    public List<BlockEdge> blocks(long me, int limit, Deadline deadline) {
        requireActor(me);
        return query(deadline, LIST_BLOCKS, rs -> new BlockEdge(readUid(rs, 1), rs.getLong(2)), uid(me), limit);
    }

    @Override
    public SocialRelationSummary batchCheckSocialRelations(List<Long> sideA, List<Long> sideB, long minFriendDurationMs,
                                                           Deadline deadline) {
        return read(deadline, new long[0], db -> {
            long now = nowMs.getAsLong();
            boolean allFriends = true;
            for (long a : new LinkedHashSet<>(sideA)) {
                for (long b : new LinkedHashSet<>(sideB)) {
                    if (exists(db, BLOCK_EXISTS, a, b) || exists(db, BLOCK_EXISTS, b, a)) {
                        return new SocialRelationSummary(true, false);
                    }
                    allFriends = allFriends && friendsLongEnough(db, a, b, minFriendDurationMs, now)
                            && friendsLongEnough(db, b, a, minFriendDurationMs, now);
                }
            }
            return new SocialRelationSummary(false, allFriends);
        });
    }

    /** 单向这条好友边存在，且要求了时长时已经满时长（时刻缺失算不满）。 */
    private boolean friendsLongEnough(Db db, long me, long peer, long minDurationMs, long now) throws SQLException {
        try (PreparedStatement ps = prepare(db, EDGE_SINCE, uid(me), uid(peer)); ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) return false;
            long since = rs.getLong(1);
            return minDurationMs == 0 || (since > 0 && now - since >= minDurationMs);
        }
    }

    // ================================================================ 守卫事务骨架

    /** 守卫缺行（多半是回收竞态）：回滚、回到事务外重补再跑。 */
    private static final class CapacityRowMissing extends Exception {
        CapacityRowMissing(long playerId) {
            super("friend_capacity 缺行 player=" + Long.toUnsignedString(playerId), null, false, false);
        }
    }

    private record GuardedResult<R>(R value, boolean commit) { }

    @FunctionalInterface
    private interface GuardedBody<R> {
        GuardedResult<R> run(Db db, Map<Long, Long> counts, long nowMs) throws SQLException;
    }

    private static <R> GuardedResult<R> commit(R value) { return new GuardedResult<>(value, true); }

    private static <R> GuardedResult<R> rollback(R value) { return new GuardedResult<>(value, false); }

    private <R> R guardedWrite(long a, long b, Deadline deadline, GuardedBody<R> body) {
        checkPair(a, b);
        long[] ids = ascending(a, b);
        for (int attempt = 1; ; attempt++) {
            requireBudget(deadline, "补容量行");
            ensureCapacityRows(ids, deadline);
            afterEnsure.run();
            requireBudget(deadline, "开守卫事务");
            try (Connection c = dataSource.getConnection()) {
                boolean autoCommit = c.getAutoCommit();
                int isolation = c.getTransactionIsolation();
                boolean finished = false;
                c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                c.setAutoCommit(false);
                try {
                    com.game.common.player.PlayerRouteAuthority.requireMeta(c,FriendActor.timeout(deadline,queryTimeoutCapSeconds),true);
                    Db db = new Db(c, deadline);
                    if (actor != null) actor.lock(c, deadline, queryTimeoutCapSeconds, ids);
                    Map<Long, Long> counts = lockCapacityRows(db, ids);
                    GuardedResult<R> result = body.run(db, counts, nowMs.getAsLong());
                    if (!result.commit()) {
                        c.rollback();
                    } else {
                        // 过了预算就不提交：gate 已经判超时，客户端看到的是失败
                        requireBudget(deadline, "提交");
                        c.commit();
                    }
                    finished = true;
                    return result.value();
                } catch (CapacityRowMissing e) {
                    c.rollback();
                    finished = true;
                    if (attempt >= CAPACITY_GUARD_MAX_ATTEMPTS) {
                        throw new FriendStoreException("容量守卫缺行，重试用尽（fail-closed）: " + e.getMessage());
                    }
                    events.guardRetry("missing_row");
                    log.warn("容量守卫缺行（多半是回收竞态），重补后重跑 第 {} 遍: {}", attempt, e.getMessage());
                } finally {
                    // 没走到提交 / 回滚（异常、Error）：先回滚再还原自动提交——切回 true 会隐式提交半截的事务
                    if (!finished) {
                        rollbackQuietly(c);
                    }
                    restore(c, autoCommit, isolation);
                }
            } catch (SQLException e) {
                throw failed("好友写事务失败", e);
            }
        }
    }

    /** 守卫：升序逐个 {@code SELECT ... FOR UPDATE}；遇到第一个缺行就返回（后面的不再锁），缺行绝不当 0。 */
    private Map<Long, Long> lockCapacityRows(Db db, long[] ids) throws SQLException, CapacityRowMissing {
        Map<Long, Long> counts = new HashMap<>();
        for (long id : ids) {
            try (PreparedStatement ps = prepare(db, LOCK_CAPACITY, uid(id)); ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new CapacityRowMissing(id);
                }
                counts.put(id, rs.getLong(1));
            }
        }
        return counts;
    }

    /** 只标记容量 INSERT 的重复主键；其他语句的 1062 不获得重试资格。 */
    private static final class CapacityInsertRace extends SQLException {
        CapacityInsertRace(SQLException cause) {
            super("Concurrent friend capacity creation", cause);
        }
    }

    /**
     * 在独立 RC 事务按无符号顺序点锁；已有容量行立即返回，不再 COUNT 或更新主键。
     * 缺行只发普通 INSERT，避免 ODKU 更新已有记录时反转 TiDB 主键索引/行锁顺序。
     * 并发创建只在容量 INSERT 明确回 1062 时回滚重读，至多三遍，共享原请求预算。
     */
    private void ensureCapacityRows(long[] ids, Deadline deadline) {
        if (actor != null) {
            // 整个补行事务先核原会话 P；重跑必须重新核验，不带旧锁或旧计数进入下一遍。
            for (int attempt = 1; ; attempt++) {
                try {
                    read(deadline, ids, db -> {
                        for (long id : ids) ensureCapacityRow(db, id);
                        return null;
                    });
                    return;
                } catch (FriendStoreException e) {
                    if (!isCapacityInsertRace(e) || attempt >= ENSURE_DEADLOCK_MAX_ATTEMPTS) throw e;
                    events.guardRetry("ensure_duplicate");
                    log.debug("Friend capacity creation raced; retrying actor transaction attempt={}", attempt);
                }
            }
        }
        try (Connection c = dataSource.getConnection()) {
            boolean autoCommit = c.getAutoCommit();
            int isolation = c.getTransactionIsolation();
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            c.setAutoCommit(false);
            try {
                Db db = new Db(c, deadline);
                for (long id : ids) {
                    for (int attempt = 1; ; attempt++) {
                        requireBudget(deadline, "补容量行");
                        try {
                            com.game.common.player.PlayerRouteAuthority.requireMeta(c,FriendActor.timeout(deadline,queryTimeoutCapSeconds),true);
                            ensureCapacityRow(db, id);
                            requireBudget(deadline,"补容量提交");c.commit();break;
                        } catch (SQLException e) {
                            c.rollback();
                            boolean duplicate = isCapacityInsertRace(e);
                            if ((!duplicate && !isDeadlock(e)) || attempt >= ENSURE_DEADLOCK_MAX_ATTEMPTS) throw e;
                            events.guardRetry(duplicate ? "ensure_duplicate" : "ensure_deadlock");
                            if (duplicate) {
                                log.debug("Friend capacity creation raced; retrying attempt={} player={}",
                                        attempt, Long.toUnsignedString(id));
                            } else {
                                AuthorityJdbc.countRolledBack(Integer.toString(MYSQL_DEADLOCK), attempt, e);
                            }
                        }
                    }
                }
            } finally {
                if (!c.getAutoCommit()) rollbackQuietly(c);
                restore(c, autoCommit, isolation);
            }
        } catch (SQLException e) {
            throw failed("补容量行失败", e);
        }
    }

    /** 已有行持锁到事务结束；缺行按权威边数插入，不能覆盖并发创建者的计数或时间。 */
    private void ensureCapacityRow(Db db, long id) throws SQLException {
        try (PreparedStatement ps = prepare(db, LOCK_CAPACITY, uid(id)); ResultSet rs = ps.executeQuery()) {
            if (rs.next()) return;
        }
        long edges = count(db, COUNT_FRIENDS, uid(id));
        try {
            update(db, ENSURE_CAPACITY, uid(id), edges, nowMs.getAsLong());
        } catch (SQLException e) {
            if (e.getErrorCode() == MYSQL_DUPLICATE_KEY) throw new CapacityInsertRace(e);
            throw e;
        }
    }

    private static boolean isCapacityInsertRace(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof CapacityInsertRace) return true;
        }
        return false;
    }

    private boolean blockedEitherWay(Db db, long a, long b) throws SQLException {
        return exists(db, LOCK_BLOCK, a, b) || exists(db, LOCK_BLOCK, b, a);
    }

    private RequestRow lockedRequest(Db db, long from, long to) throws SQLException {
        try (PreparedStatement ps = prepare(db, LOCK_REQUEST, uid(from), uid(to)); ResultSet rs = ps.executeQuery()) {
            return rs.next() ? new RequestRow(from, to, rs.getInt(1), readUid(rs, 2), rs.getLong(3)) : null;
        }
    }

    private void insertEdge(Db db, long a, long b, long now) throws SQLException {
        int inserted = update(db, INSERT_EDGE, uid(a), uid(b), now);
        if (inserted > 1) {
            throw new SQLException("INSERT IGNORE friend 影响了 " + inserted + " 行");
        }
        if (inserted == 1) {
            // SQL 里没有上限条件：完全依赖守卫与前面的判满
            update(db, INCREMENT_COUNT, uid(a));
        }
    }

    /**
     * 双向删边，真删到才减计数；减计数 0 行（下溢）只记 ERROR 不回滚：边已经删了，回滚会把一次正确的删好友变成失败。
     *
     * @return 有没有真的删掉边
     */
    private boolean deleteFriendEdges(Db db, long a, long b, long now) throws SQLException {
        boolean removed = false;
        for (long[] pair : new long[][] {{a, b}, {b, a}}) {
            if (update(db, DELETE_EDGE, uid(pair[0]), uid(pair[1])) != 1) continue;
            removed = true;
            if (update(db, DECREMENT_COUNT, now, uid(pair[0])) == 0) {
                events.countUnderflow();
                log.error("Friend count underflow prevented, count differs from edges player={}", Long.toUnsignedString(pair[0]));
            }
        }
        return removed;
    }

    // ================================================================ JDBC 小工具

    private boolean exists(Db db, String sql, long a, long b) throws SQLException {
        try (PreparedStatement ps = prepare(db, sql, uid(a), uid(b)); ResultSet rs = ps.executeQuery()) {
            return rs.next();
        }
    }

    private long count(Db db, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = prepare(db, sql, args); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private int update(Db db, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = prepare(db, sql, args)) {
            return ps.executeUpdate();
        }
    }

    private boolean autocommitExists(Deadline deadline, String sql, Object... args) {
        return read(deadline, new long[0], db -> {
            try (PreparedStatement ps = prepare(db, sql, args); ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        });
    }

    /** 一条写语句单独一个写事务；客户端视图先锁双方角色行。 */
    private int singleStatementWrite(long me, long target, Deadline deadline, String what, String sql, Object... args) {
        return writeTransaction(deadline, what, db -> {
            if (actor != null) actor.lock(db.c(), deadline, queryTimeoutCapSeconds, me, target);
            return update(db, sql, args);
        });
    }

    /**
     * 不拿容量守卫的显式 READ COMMITTED 写事务，提交前再查一次预算（与守卫事务同一条提交点规则），过了就回滚、抛 {@link FriendStoreException}。
     * 不用自动提交：查询超时 = 剩余预算向上取整到秒，截止前一刻发出的语句在锁等待里还能再跑近 1 s，被驱动取消之前拿到锁就自行提交了；
     * 取消本身要另开连接发 KILL QUERY，连接慢时更晚。放进事务后语句跑过截止只会回滚，COMMIT 只在截止之前发出。
     */
    private <T> T writeTransaction(Deadline deadline, String what, SqlBody<T> body) {
        requireBudget(deadline, what);
        try (Connection c = dataSource.getConnection()) {
            boolean autoCommit = c.getAutoCommit();
            int isolation = c.getTransactionIsolation();
            boolean finished = false;
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            c.setAutoCommit(false);
            try {
                com.game.common.player.PlayerRouteAuthority.requireMeta(c,FriendActor.timeout(deadline,queryTimeoutCapSeconds),true);
                T value = body.run(new Db(c, deadline));
                requireBudget(deadline, what + "提交");
                c.commit();
                finished = true;
                return value;
            } finally {
                // 同守卫事务：没走到提交（超预算、语句失败）先回滚再还原自动提交——切回 true 会隐式提交半截的事务
                if (!finished) {
                    rollbackQuietly(c);
                }
                restore(c, autoCommit, isolation);
            }
        } catch (SQLException e) {
            throw failed("好友写失败", e);
        }
    }

    /** S19：{总数, 是否已拉黑 target}。 */
    private long[] autocommitBlockQuota(Deadline deadline, long target, long me) {
        return read(deadline, new long[0], db -> {
            try (PreparedStatement ps = prepare(db, BLOCK_QUOTA, uid(target), uid(me)); ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new long[] {rs.getLong(1), rs.getLong(2)};
            }
        });
    }

    @FunctionalInterface
    private interface RowMapper<T> {
        T map(ResultSet rs) throws SQLException;
    }

    private <T> List<T> query(Deadline deadline, String sql, RowMapper<T> mapper, Object... args) {
        return read(deadline, new long[0], db -> {
            try (PreparedStatement ps = prepare(db, sql, args); ResultSet rs = ps.executeQuery()) {
                List<T> out = new ArrayList<>();
                while (rs.next()) out.add(mapper.map(rs));
                return out;
            }
        });
    }

    @FunctionalInterface
    private interface SqlBody<T> {
        T run(Db db) throws SQLException;
    }

    /** 会话读取与补容量在同一事务持有 P；系统读取保留原自动提交语义。 */
    private <T> T read(Deadline deadline, long[] players, SqlBody<T> body) {
        requireBudget(deadline, "读");
        try (Connection c = dataSource.getConnection()) {
            if (actor == null) return body.run(new Db(c, deadline));
            boolean autoCommit = c.getAutoCommit();
            int isolation = c.getTransactionIsolation();
            boolean finished = false;
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            c.setAutoCommit(false);
            try {
                actor.lock(c, deadline, queryTimeoutCapSeconds, players);
                T value = body.run(new Db(c, deadline));
                requireBudget(deadline, "读事务提交");
                c.commit();
                finished = true;
                return value;
            } finally {
                if (!finished) rollbackQuietly(c);
                restore(c, autoCommit, isolation);
            }
        } catch (SQLException e) {
            throw failed("好友读事务失败", e);
        }
    }

    /** 每条语句：预算用完就不发；查询超时 = min(上限, 剩余预算向上取整到秒)。 */
    private PreparedStatement prepare(Db db, String sql, Object... args) throws SQLException {
        long remaining = db.deadline().remainingMillis();
        if (remaining <= 0) {
            throw new SQLException("超过请求预算，不再执行: " + sql.substring(0, Math.min(40, sql.length())));
        }
        int timeout = (int) Math.max(1, (remaining + 999) / 1000);
        if (queryTimeoutCapSeconds > 0) {
            timeout = Math.min(timeout, queryTimeoutCapSeconds);
        }
        PreparedStatement ps = db.c().prepareStatement(sql);
        try {
            ps.setQueryTimeout(timeout);
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return ps;
        } catch (SQLException | RuntimeException e) {
            ps.close();
            throw e;
        }
    }

    private static void requireBudget(Deadline deadline, String what) {
        if (deadline.expired()) {
            throw new FriendStoreException("超过请求预算（" + what + "之前），不再继续");
        }
    }

    private static void restore(Connection c, boolean autoCommit, int isolation) {
        try {
            if (c.getAutoCommit() != autoCommit) {
                c.setAutoCommit(autoCommit);
            }
            if (c.getTransactionIsolation() != isolation) {
                c.setTransactionIsolation(isolation);
            }
        } catch (SQLException e) {
            log.warn("还原连接状态失败: {}", e.toString());
        }
    }

    private static void rollbackQuietly(Connection c) {
        try {
            c.rollback();
        } catch (SQLException e) {
            log.warn("回滚失败: {}", e.toString());
        }
    }

    private static FriendStoreException failed(String message, SQLException e) {
        countRolledBack(e);
        return new FriendStoreException(message, e);
    }

    /**
     * 整笔没写进库的（死锁、等锁超时、写冲突、提交前断开）按原因计数。好友服不重做：玩家看到一次 1003，清理留给下一轮；不计数，死锁告警就看不见它们。
     * 提交结局未知的，受管连接已换成不带错误号的异常，不会算进来。
     */
    static void countRolledBack(SQLException e) {
        String cause = AuthorityJdbc.rolledBackCause(e, false);
        if (cause != null) {
            AuthorityJdbc.countRolledBack(cause, 1, e);
        }
    }

    /** 只认错误号 1213，沿 cause 链找（不做文本匹配）。 */
    static boolean isDeadlock(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getErrorCode() == MYSQL_DEADLOCK) {
                return true;
            }
        }
        return false;
    }

    /** 0 与「自己对自己」由上层挡住；到这里就是程序错误（上层定性 1003 并记 ERROR）。 */
    private static void checkPair(long a, long b) {
        if (a == 0 || b == 0 || a == b) {
            throw new IllegalArgumentException("非法玩家对 " + Long.toUnsignedString(a) + "," + Long.toUnsignedString(b));
        }
    }

    /** 两个玩家号按无符号升序、去重。 */
    static long[] ascending(long a, long b) {
        if (a == b) {
            return new long[] {a};
        }
        return Long.compareUnsigned(a, b) < 0 ? new long[] {a, b} : new long[] {b, a};
    }

    /** 无符号 64 位玩家号的绑定值：大于 Long.MAX_VALUE 的用 BigInteger（BIGINT UNSIGNED 不收负数）。 */
    static Object uid(long id) {
        return id >= 0 ? (Object) id : new BigInteger(Long.toUnsignedString(id));
    }

    /** 读 BIGINT UNSIGNED 列为无符号 64 位玩家号（驱动对超过 Long.MAX_VALUE 的值给 BigInteger）。 */
    static long readUid(ResultSet rs, int column) throws SQLException {
        Object value = rs.getObject(column);
        if (value instanceof BigInteger big) {
            return big.longValue();
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        throw new SQLException("列 " + column + " 不是数字: " + value);
    }
}
