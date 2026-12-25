package com.game.inbox.store;

import com.game.discovery.sql.AuthorityJdbc;
import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerRouteAuthority;
import com.game.common.inbox.InboxShards;
import com.game.proto.player_inbox.PlayerInboxItemState;
import com.game.proto.player_inbox.player_inbox_item_row;
import com.game.proto.player_inbox.player_inbox_stream;
import com.google.protobuf.ByteString;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * 收件箱各表的 SQL 片段与行映射（表结构的唯一事实源是同步来的契约 {@code proto/player_inbox/player_inbox_table.proto}，
 * 由 {@link InboxTables} 经 game-pbmysql 建表；业务 SQL 手写，行直接读进契约里的表 message，不另写并行的 Java 行类）。
 * 列名一律加反引号（operator / action / state 等与 SQL 关键字同名）。uint64 列经 {@link AuthorityJdbc#u64} 绑定 / 读取，uint32 列按无符号绑定。
 */
final class InboxSql {

    // 全部写路径先持meta/完整zone围栏/P，再碰流或条目；预读玩家存在不能替代提交复核。
    record Owner(String account, long revision) {}

    /** 玩家行不在库里。注销会硬删玩家行、玩家号永不复用，所以它就是「角色已删除」，之后不会再变。 */
    static final class RoleAbsent extends SQLException {
        RoleAbsent() {
            super("inbox owner role does not exist");
        }
    }

    /** 角色这一刻核不过（寄售封存、归属事实不全、原归属对不上）：不是终局，内部生产方退避重投。 */
    static final class RoleUnverified extends SQLException {
        RoleUnverified(String why, Throwable cause) {
            super(why, cause);
        }
    }

    static Owner lockPlayer(AuthorityJdbc.Session session, Deadline budget, long player) throws SQLException {
        int timeout = (int)Math.max(1, Math.min(3, (budget.remainingMillis() + 999) / 1000));
        PlayerRouteAuthority.lock(session.connection(), java.util.List.of(player), timeout);
        Owner owner = session.one("SELECT account,owner_revision,owner_epoch,owner_released,trade_listing_id FROM player WHERE player_id=? FOR UPDATE", row -> {
            if (!"0".equals(row.getString(5))) throw new RoleUnverified("inbox owner role is frozen by a trade listing", null);
            String account = row.getString(1);
            long revision, epoch;
            try { revision=Long.parseLong(row.getString(2));epoch=Long.parseLong(row.getString(3)); }
            catch (NumberFormatException invalid) { throw new RoleUnverified("inbox owner revision or epoch is not a number", invalid); }
            String released = row.getString(4);
            if (account == null || account.isEmpty() || revision <= 0 || epoch < 0 || (!"0".equals(released) && !"1".equals(released)))
                throw new RoleUnverified("inbox owner account, revision, epoch or release flag is missing or out of range", null);
            return new Owner(account, revision);
        }, u64(player));
        if (owner == null) throw new RoleAbsent();
        return owner;
    }

    /** 未终局条目的原归属只能核验，不能从当前目录修补或转授给新主人。 */
    static void requireOriginalOwner(player_inbox_item_row row, Owner owner) throws SQLException {
        if (row != null && !com.game.inbox.rules.InboxRules.terminal(row.getState())
                && (row.getState() != PENDING || row.getOwnerRevision() <= 0
                || row.getOwnerRevision() != owner.revision() || !row.getOwnerAccount().equals(owner.account())))
            throw new RoleUnverified("an open inbox item belongs to an earlier owner or has an unknown state", null);
    }

    static final String STREAM_TABLE = "player_inbox_stream";
    static final String ITEM_TABLE = "player_inbox_item";
    static final String AUDIT_TABLE = "player_inbox_audit";

    /**
     * 写在 {@link #ITEM_TABLE} 后面，钉住 (shard, player_id, state, domain, seq) 这条索引。取一名玩家某种状态的条目一律带上它：终态行永久留着，
     * 主键又以同一名玩家打头、也给得出 seq 次序，带 LIMIT 时数据库可能觉得走主键更便宜，那就要从他的第一条历史翻起。
     * 索引名只是契约里的位次，{@code InboxStateIndexTest} 核对它指的是哪几列。
     */
    static final String FORCE_STATE_INDEX = " FORCE INDEX (`idx_player_inbox_item_1`)";

    static final String STREAM_COLUMNS = "`shard`,`player_id`,`domain`,`next_seq`,`fence_epoch`,`open_count`,`notify_due_ms`,`created_ms`,"
            + "`updated_ms`";
    static final String ITEM_COLUMNS = "`shard`,`player_id`,`domain`,`seq`,`msg_type`,`producer_kind`,`request_id`,`content_sha256`,`payload`,"
            + "`state`,`directive`,`void_reason`,`delivery_count`,`last_delivered_epoch`,`last_delivered_ms`,`outcome_reason`,"
            + "`finalized_by`,`decided_epoch`,`issued_at_ms`,`created_ms`,`updated_ms`,`operator_name`,`note`,`owner_account`,`owner_revision`";
    /** 按玩家对账仅需判定列（不读 payload，避免大载荷耗尽调用预算）。 */
    static final String RECONCILE_ITEM_COLUMNS = "`player_id`,`domain`,`seq`,`msg_type`,`request_id`,`state`,`outcome_reason`,`finalized_by`";
    /** 核原归属仅需的列。 */
    static final String ITEM_OWNER_COLUMNS = "`domain`,`state`,`owner_account`,`owner_revision`";
    static final String AUDIT_COLUMNS = "`shard`,`player_id`,`domain`,`seq`,`action`,`operator`,`peer_addr`,`reason`,`created_ms`,"
            + "`msg_type`,`request_id`,`issued_at_ms`,`content_sha256`,`payload`,`void_reason`,`approval_id`,`approver`";

    static final String STREAM_PK = "`shard` = ? AND `player_id` = ? AND `domain` = ?";
    static final String ITEM_PK = "`shard` = ? AND `player_id` = ? AND `domain` = ? AND `seq` = ?";

    /** 终态集合的 SQL 字面量（APPLIED / REJECTED / VOIDED / SETTLED_UNKNOWN），由枚举值拼出而不是手写数字。 */
    static final String TERMINAL_STATES = "(" + PlayerInboxItemState.PLAYER_INBOX_ITEM_APPLIED_VALUE + ","
            + PlayerInboxItemState.PLAYER_INBOX_ITEM_REJECTED_VALUE + "," + PlayerInboxItemState.PLAYER_INBOX_ITEM_VOIDED_VALUE + ","
            + PlayerInboxItemState.PLAYER_INBOX_ITEM_SETTLED_UNKNOWN_VALUE + ")";

    static final int PENDING = PlayerInboxItemState.PLAYER_INBOX_ITEM_PENDING_VALUE;

    /** 按 seq 升序取一名玩家一个域里没终结的条目：shard、player_id、domain、PENDING、条数。 */
    static final String PENDING_ITEMS_SQL = "SELECT " + ITEM_COLUMNS + " FROM " + ITEM_TABLE + FORCE_STATE_INDEX
            + " WHERE `shard` = ? AND `player_id` = ? AND `domain` = ? AND `state` = ? ORDER BY `seq` ASC LIMIT ?";
    /** 取一名玩家全部没终结的条目，状态缺失或不认识的也算：shard、player_id、条数。 */
    static final String OPEN_ITEM_OWNERS_SQL = "SELECT " + ITEM_OWNER_COLUMNS + " FROM " + ITEM_TABLE + FORCE_STATE_INDEX
            + " WHERE `shard` = ? AND `player_id` = ? AND (`state` IS NULL OR `state` NOT IN " + TERMINAL_STATES + ") LIMIT ?";

    private InboxSql() {
    }

    /** uint64 → JDBC 参数。 */
    static Object u64(long bits) {
        return AuthorityJdbc.u64(bits);
    }

    /** uint32 → JDBC 参数（按无符号）。 */
    static long u32(int bits) {
        return Integer.toUnsignedLong(bits);
    }

    static long u64(ResultSet row, String column) throws SQLException {
        Object value = row.getObject(column);
        if (value instanceof Number number) {
            return number.longValue();
        }
        throw new SQLException("uint64 column " + column + " cannot be decoded: " + value);
    }

    static int u32(ResultSet row, String column) throws SQLException {
        return (int) row.getLong(column);
    }

    static ByteString bytes(ResultSet row, String column) throws SQLException {
        byte[] value = row.getBytes(column);
        return value == null ? ByteString.EMPTY : ByteString.copyFrom(value);
    }

    static String text(ResultSet row, String column) throws SQLException {
        String value = row.getString(column);
        return value == null ? "" : value;
    }

    static player_inbox_stream stream(ResultSet row) throws SQLException {
        return player_inbox_stream.newBuilder()
                .setShard(u32(row, "shard"))
                .setPlayerId(u64(row, "player_id"))
                .setDomain(u32(row, "domain"))
                .setNextSeq(u64(row, "next_seq"))
                .setFenceEpoch(u64(row, "fence_epoch"))
                .setOpenCount(u32(row, "open_count"))
                .setNotifyDueMs(u64(row, "notify_due_ms"))
                .setCreatedMs(u64(row, "created_ms"))
                .setUpdatedMs(u64(row, "updated_ms"))
                .build();
    }

    static player_inbox_item_row item(ResultSet row) throws SQLException {
        return player_inbox_item_row.newBuilder()
                .setShard(u32(row, "shard"))
                .setPlayerId(u64(row, "player_id"))
                .setDomain(u32(row, "domain"))
                .setSeq(u64(row, "seq"))
                .setMsgType(u32(row, "msg_type"))
                .setProducerKind(u32(row, "producer_kind"))
                .setRequestId(u64(row, "request_id"))
                .setContentSha256(bytes(row, "content_sha256"))
                .setPayload(bytes(row, "payload"))
                .setState(u32(row, "state"))
                .setDirective(u32(row, "directive"))
                .setVoidReason(u32(row, "void_reason"))
                .setDeliveryCount(u32(row, "delivery_count"))
                .setLastDeliveredEpoch(u64(row, "last_delivered_epoch"))
                .setLastDeliveredMs(u64(row, "last_delivered_ms"))
                .setOutcomeReason(u32(row, "outcome_reason"))
                .setFinalizedBy(u32(row, "finalized_by"))
                .setDecidedEpoch(u64(row, "decided_epoch"))
                .setIssuedAtMs(u64(row, "issued_at_ms"))
                .setCreatedMs(u64(row, "created_ms"))
                .setUpdatedMs(u64(row, "updated_ms"))
                .setOperatorName(text(row, "operator_name"))
                .setNote(text(row, "note"))
                .setOwnerAccount(text(row, "owner_account"))
                .setOwnerRevision(u64(row, "owner_revision"))
                .build();
    }

    /** 仅解码单人对账所需的判定列，不读 payload。 */
    static player_inbox_item_row reconcileItem(ResultSet row) throws SQLException {
        return player_inbox_item_row.newBuilder()
                .setPlayerId(u64(row, "player_id"))
                .setDomain(u32(row, "domain"))
                .setSeq(u64(row, "seq"))
                .setMsgType(u32(row, "msg_type"))
                .setRequestId(u64(row, "request_id"))
                .setState(u32(row, "state"))
                .setOutcomeReason(u32(row, "outcome_reason"))
                .setFinalizedBy(u32(row, "finalized_by"))
                .build();
    }

    /** 仅解码 {@link #ITEM_OWNER_COLUMNS}，不读 payload。 */
    static player_inbox_item_row itemOwner(ResultSet row) throws SQLException {
        return player_inbox_item_row.newBuilder()
                .setDomain(u32(row, "domain"))
                .setState(u32(row, "state"))
                .setOwnerAccount(text(row, "owner_account"))
                .setOwnerRevision(u64(row, "owner_revision"))
                .build();
    }

    /**
     * 读出时的断言（TiDB 不执行 CHECK，shard 一致性靠唯一计算函数 + 读出断言）。只拦得住<b>按分片扫描</b>读出来的行：
     * 按玩家的读写一律带 WHERE shard = rowShard(player_id)，shard 写错的行根本查不出来。分片公式由金样单测钉死（InboxShardsTest）。
     */
    static void checkRowShard(int shard, long playerId) throws SQLException {
        int want = InboxShards.rowShard(playerId);
        if (shard != want) {
            throw new SQLException("inbox row shard does not match its player_id shard=" + shard + " player_id="
                    + Long.toUnsignedString(playerId) + " want=" + want);
        }
    }

    /** n 个占位符。 */
    static String placeholders(int n) {
        return n <= 0 ? "" : "?,".repeat(n - 1) + "?";
    }

    /** 主键 / 唯一键冲突（MySQL 1062，H2 SQLState 23505）：并发同键入箱。 */
    static boolean duplicateKey(SQLException e) {
        return e.getErrorCode() == 1062 || "23505".equals(e.getSQLState());
    }
}
