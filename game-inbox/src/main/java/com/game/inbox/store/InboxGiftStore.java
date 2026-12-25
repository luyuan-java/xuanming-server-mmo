package com.game.inbox.store;

import static com.game.inbox.store.InboxSql.u64;
import static com.game.inbox.store.InboxStore.tip;

import com.game.common.deadline.Deadline;
import com.game.common.inbox.InboxShards;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.discovery.sql.AuthorityJdbc.Session;
import com.game.inbox.metrics.InboxMetrics;
import com.game.inbox.rules.InboxRules;
import com.game.inbox.rules.InboxTips;
import com.game.inbox.store.InboxStore.EnqueueParams;
import com.game.inbox.store.InboxStore.EnqueueResult;
import com.game.pbmysql.PbMysql;
import com.game.proto.player_inbox.CosmeticGiftCreditPayload;
import com.game.proto.player_inbox.CosmeticGiftRefundPayload;
import com.game.proto.player_inbox.CosmeticGiftRevokePayload;
import com.game.proto.player_inbox.PlayerInboxCosmeticGiftView;
import com.game.proto.player_inbox.PlayerInboxGiftRevokeState;
import com.game.proto.player_inbox.PlayerInboxItemState;
import com.game.proto.player_inbox.PlayerInboxMessageType;
import com.game.proto.player_inbox.PlayerInboxProducerKind;
import com.game.proto.player_inbox.RevokeCosmeticGiftsRequest;
import com.game.proto.player_inbox.RevokeCosmeticGiftsResponse;
import com.game.proto.player_inbox.player_inbox_gift_ledger_row;
import com.game.proto.player_inbox.player_inbox_gift_refund_row;
import com.game.proto.player_inbox.player_inbox_item_row;
import com.game.table.AppearanceErrorTip;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 好友赠礼在收件箱库里的两张表（mmorpg {@code gift_refund.go} / {@code gift_ledger.go}，设计 fair-monetization-v2-asset-seams §2.3、§7）：
 * <ul>
 *   <li><b>退款发件行</b>：到账条目终结成「礼没送到」（被拒收、作废、受赠方已删角）的同一事务里记一行，退款循环把它投进送礼方的收件箱，
 *       有了终局才删行。同一礼单号只入箱一次（送礼方收件箱的永久收据），所以至多退一次；投不进就一直退避重试，欠的钱不放弃；</li>
 *   <li><b>礼单台账</b>：到账入箱的同一事务里记一行，供付款被渠道撤销之后按送礼方找礼单。运维发起只把行改成「已发起」，
 *       撤回循环等到账收下之后才把撤回投进受赠方的收件箱。不作废没执行的到账：作废会按「礼没送到」退款给付款已被撤销的账号。</li>
 * </ul>
 * 两张表都按送礼方分片。锁序：行的插入排在 角色 → 流 → 条目 之后；循环的落定是单语句短事务，入箱走收件方自己的事务，不同时持两边的锁。
 * 线程安全（构造后只读）。
 */
public final class InboxGiftStore {

    private static final Logger log = LoggerFactory.getLogger(InboxGiftStore.class);

    /** 两个循环每片每轮最多处理的行数。 */
    public static final int PER_SHARD_LIMIT = 100;
    /** 一次撤回至多选的礼单数。每人每周送礼有次数上限，正常的时间窗到不了这个数。 */
    static final int REVOKE_MAX_SELECTED = 200;
    /** 投递一行（入箱加一次提醒）的预算。 */
    private static final Duration RELAY_BUDGET = Duration.ofSeconds(3);
    /** 计划摘要的固定前缀；改算法就换版本号，旧摘要自然对不上。 */
    private static final String REVOKE_PLAN_DOMAIN = "player_inbox.gift_revoke_plan.v1";

    /** 退款载荷里的 reason，进内容摘要：已用过的取值不改。 */
    static final String REFUND_ALREADY_OWNED = "recipient_already_owned";
    static final String REFUND_GRANT_REJECTED = "recipient_grant_rejected";
    static final String REFUND_RECIPIENT_REMOVED = "recipient_removed";

    private static final PbMysql TABLES = InboxTables.registry();
    static final String REFUND_TABLE = "player_inbox_gift_refund";
    static final String LEDGER_TABLE = "player_inbox_gift_ledger";
    private static final String GIFT_PK = "`shard` = ? AND `sender_player_id` = ? AND `gift_id` = ?";
    private static final int NONE = PlayerInboxGiftRevokeState.PLAYER_INBOX_GIFT_REVOKE_NONE_VALUE;
    private static final int REQUESTED = PlayerInboxGiftRevokeState.PLAYER_INBOX_GIFT_REVOKE_REQUESTED_VALUE;

    private final AuthorityJdbc jdbc;
    private final InboxStore inbox;
    private final Set<PlayerInboxMessageType> allowed;
    private final InboxMetrics metrics;
    private final LongSupplier nowMs;

    public InboxGiftStore(AuthorityJdbc jdbc, InboxStore inbox, Set<PlayerInboxMessageType> allowed, InboxMetrics metrics,
                          LongSupplier nowMs) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.inbox = Objects.requireNonNull(inbox, "inbox");
        this.allowed = Set.copyOf(allowed);
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.nowMs = Objects.requireNonNull(nowMs, "nowMs");
    }

    // ================================================================ 与条目同事务的两笔记账

    /**
     * 终结一条到账的同一事务里记下欠送礼方的退款；别的类型、没付灵石的赠礼什么也不做。载荷入箱时校验过，这里解不开说明行坏了：抛出让整个事务
     * 回滚，不能终结了条目却没记退款。
     */
    static void recordRefundOwed(Session s, player_inbox_item_row item, String reason, long now) throws SQLException {
        if (item.getMsgType() != PlayerInboxMessageType.PLAYER_INBOX_MSG_COSMETIC_GIFT_CREDIT_VALUE) {
            return;
        }
        String where = "player=" + Long.toUnsignedString(item.getPlayerId()) + " seq=" + Long.toUnsignedString(item.getSeq());
        CosmeticGiftCreditPayload credit;
        try {
            credit = CosmeticGiftCreditPayload.parseFrom(item.getPayload());
        } catch (InvalidProtocolBufferException broken) {
            throw new SQLException("gift credit payload is not decodable, the item cannot be settled without its refund: " + where, broken);
        }
        long paid = credit.getPaidDiamond();
        if (paid == 0) {
            return;
        }
        long sender = credit.getSenderPlayerId();
        long gift = credit.getGiftId();
        if (sender == 0 || gift == 0 || paid < 0) {
            throw new SQLException("gift credit has no sender or gift id, or its amount is out of range, the item cannot be settled without its refund: " + where);
        }
        boolean created = insertNew(s, player_inbox_gift_refund_row.newBuilder()
                .setShard(InboxShards.rowShard(sender)).setSenderPlayerId(sender).setGiftId(gift).setRecipientPlayerId(item.getPlayerId())
                .setRefundDiamond(paid).setReason(reason).setIssuedAtMs(now).setNextAttemptMs(now).setCreatedMs(now).build());
        if (!created) {
            log.error("[PlayerInbox] refund for this gift is already recorded, the first one is kept sender={} gift={} {}; a gift should have one credit, check where gift ids come from",
                    Long.toUnsignedString(sender), Long.toUnsignedString(gift), where);
        }
    }

    /** 消费方的结局 → 退款原因：「已拥有」单列，其余（授予不了、作废指令下跳过）都算授予不了。 */
    static String refundReason(PlayerInboxItemState state, int outcomeReason) {
        return state == PlayerInboxItemState.PLAYER_INBOX_ITEM_REJECTED && outcomeReason == AppearanceErrorTip.appearance_error.kCosmeticGiftTargetAlreadyOwned_VALUE
                ? REFUND_ALREADY_OWNED : REFUND_GRANT_REJECTED;
    }

    /** 新建到账条目的同一事务里记一行台账；没付灵石的赠礼不记（撤回只为付款被撤销准备）。 */
    static void recordLedger(Session s, EnqueueParams p, long now) throws SQLException {
        CosmeticGiftCreditPayload credit;
        try {
            credit = CosmeticGiftCreditPayload.parseFrom(p.payload());
        } catch (InvalidProtocolBufferException broken) {
            throw new SQLException("gift credit payload is not decodable", broken);
        }
        if (credit.getPaidDiamond() == 0) {
            return;
        }
        long sender = credit.getSenderPlayerId();
        boolean created = insertNew(s, player_inbox_gift_ledger_row.newBuilder()
                .setShard(InboxShards.rowShard(sender)).setSenderPlayerId(sender).setGiftId(credit.getGiftId())
                .setRecipientPlayerId(p.playerId()).setTargetKind(credit.getTargetKind()).setTargetIdU32(credit.getTargetIdU32())
                .setTargetIdStr(credit.getTargetIdStr()).setPaidDiamond(credit.getPaidDiamond()).setCreditIssuedAtMs(p.issuedAtMs())
                .setCreditedMs(now).build());
        if (!created) {
            // 到账按 (受赠方, SCENE, 礼单号) 判重没有错，撞上只可能是同一礼单号到了另一名受赠方：缺陷在礼单号来源，不回滚这次到账
            log.error("[PlayerInbox] gift ledger already has this gift, the first row is kept sender={} gift={} recipient={}; check where gift ids come from", Long.toUnsignedString(sender),
                    Long.toUnsignedString(credit.getGiftId()), Long.toUnsignedString(p.playerId()));
        }
    }

    /** 插入一行；主键已有 → false。不用 INSERT IGNORE：它会把越界、截断也降成警告，金额列不能那样写进去。 */
    private static boolean insertNew(Session s, Message row) throws SQLException {
        try {
            TABLES.insert(s.connection(), row);
            return true;
        } catch (SQLException e) {
            if (InboxSql.duplicateKey(e)) {
                return false;
            }
            throw e;
        }
    }

    // ================================================================ 投递结局（退款与撤回同一套规则）

    enum Action {
        /** 没有结局，或暂时进不去：按退避推迟。 */
        RETRY,
        /** 有了终局：退款删行，撤回离开「已发起」。 */
        SETTLE,
        /** 签发过了时间窗而收件箱没有收据：换成现在的签发时刻，下一轮按新时刻投。 */
        REISSUE
    }

    /**
     * @param result 指标取值（{@link InboxMetrics#GIFT_REFUND_RELAY_RESULTS} / {@link InboxMetrics#GIFT_REVOKE_RELAY_RESULTS}）
     * @param alarm  打 ERROR：只可能是缺陷、配置没开或时钟错乱
     */
    record Relay(Action action, String result, boolean alarm) {
    }

    /**
     * 入箱结局 → 这一行怎么处置。「已过时间窗」只在签发早于 now − 7 天时换签发时刻：入箱判重排在时间窗之前、收据永久，回它就证明对方没收过
     * 这张礼单；旧时刻从此永远在窗外，不会有另一次按旧时刻的投递再进得去。签发时刻在未来不换，等时钟追上。
     */
    static Relay decide(EnqueueResult enqueued, Exception failure, String removedResult, long issuedAtMs, long now) {
        if (failure != null) {
            return new Relay(Action.RETRY, failure instanceof InboxSql.RoleUnverified ? "role_unverified" : "error", false);
        }
        int tip = enqueued.tip();
        if (tip == 0) {
            return new Relay(Action.SETTLE, enqueued.created() ? "delivered" : "duplicate", false);
        } else if (tip == InboxTips.ROLE_REMOVED) {
            return new Relay(Action.SETTLE, removedResult, false);
        } else if (tip == InboxTips.IDEMPOTENCY_CONFLICT) {
            return new Relay(Action.SETTLE, "conflict", true);
        } else if (tip == InboxTips.ISSUED_OUT_OF_WINDOW && issuedAtMs < now - InboxRules.ISSUED_AT_MAX_PAST.toMillis()) {
            return new Relay(Action.REISSUE, "reissued", false);
        } else if (tip == InboxTips.FULL) {
            return new Relay(Action.RETRY, "full", false);
        } else if (tip == InboxTips.STORE_UNAVAILABLE) {
            return new Relay(Action.RETRY, "error", false);
        }
        return new Relay(Action.RETRY, "rejected", true);
    }

    /** 第 attempts 次没投进之后的等待：2 秒起翻倍，5 分钟封顶，不设次数上限。 */
    static long backoffMs(int attempts) {
        return Integer.compareUnsigned(attempts, 8) >= 0 ? 300_000 : Math.min(2_000L << attempts, 300_000);
    }

    private void execute(String sql, Object... args) throws SQLException {
        jdbc.tx(Deadline.after(InboxMaintenanceStore.STATEMENT_BUDGET.toMillis()), s -> s.update(sql, args));
    }

    private <T extends Message> List<T> due(Class<T> type, String where, Object... args) throws SQLException {
        return jdbc.read(Deadline.after(InboxMaintenanceStore.STATEMENT_BUDGET.toMillis()), s -> TABLES.findAll(s.connection(), type, where, args));
    }

    // ================================================================ 退款循环

    /** 一个分片里到期的退款，最早到期的在前（走 (shard, next_attempt_ms) 索引）。 */
    public List<player_inbox_gift_refund_row> dueRefunds(int shard, long now) throws SQLException {
        List<player_inbox_gift_refund_row> rows = due(player_inbox_gift_refund_row.class,
                "`shard` = ? AND `next_attempt_ms` <= ? ORDER BY `next_attempt_ms` LIMIT ?", shard, u64(now), PER_SHARD_LIMIT);
        for (player_inbox_gift_refund_row row : rows) {
            InboxSql.checkRowShard(row.getShard(), row.getSenderPlayerId());
        }
        return rows;
    }

    /** 把一笔退款投进送礼方的收件箱，再按结局删行、推迟或换签发时刻。落定失败时行原样留着，下一轮再投，收件箱按礼单号回 DUPLICATE。 */
    public String relayRefund(player_inbox_gift_refund_row row) {
        // 载荷逐字段由行重建：同一行每次投的字节相同，内容摘要不变
        byte[] payload = CosmeticGiftRefundPayload.newBuilder().setGiftId(row.getGiftId()).setRecipientPlayerId(row.getRecipientPlayerId())
                .setRefundDiamond(row.getRefundDiamond()).setReason(row.getReason()).build().toByteArray();
        EnqueueResult enqueued = null;
        Exception failure = null;
        try {
            enqueued = inbox.enqueue(Deadline.after(RELAY_BUDGET.toMillis()), new EnqueueParams(row.getSenderPlayerId(),
                    PlayerInboxMessageType.PLAYER_INBOX_MSG_COSMETIC_GIFT_REFUND, PlayerInboxProducerKind.PLAYER_INBOX_PRODUCER_INBOX_GIFT_REFUND,
                    row.getGiftId(), row.getIssuedAtMs(), payload, "player_inbox", "", null));
        } catch (SQLException | RuntimeException e) {
            failure = e;
        }
        long now = nowMs.getAsLong();
        Relay relay = decide(enqueued, failure, "sender_removed", row.getIssuedAtMs(), now);
        metrics.giftRefundRelay(relay.result());
        String who = "sender=" + Long.toUnsignedString(row.getSenderPlayerId()) + " gift=" + Long.toUnsignedString(row.getGiftId())
                + " recipient=" + Long.toUnsignedString(row.getRecipientPlayerId()) + " refund_diamond=" + row.getRefundDiamond()
                + " reason=" + row.getReason() + " attempts=" + Integer.toUnsignedString(row.getAttempts());
        try {
            settleRefund(row, relay, now);
        } catch (SQLException | RuntimeException e) {
            log.error("[PlayerInbox] gift refund result={} but updating its outbox row failed {}; the next round delivers again and the sender's inbox answers DUPLICATE", relay.result(), who, e);
        }
        report("gift refund", relay, who, enqueued, failure, "conflict".equals(relay.result())
                ? "row deleted: the sender's inbox already has a different refund under this gift id (a defect), check both by hand"
                : "row kept, retrying with backoff: check that enqueue-types lists COSMETIC_GIFT_REFUND, that every scene consumes, and the clock");
        return relay.result();
    }

    /** 三种写都带读出时的 issued_at_ms 作条件，推迟另带 next_attempt_ms：换届前后两个副本同时处理一行时只有一方生效。 */
    private void settleRefund(player_inbox_gift_refund_row row, Relay relay, long now) throws SQLException {
        Object shard = row.getShard();
        Object sender = u64(row.getSenderPlayerId());
        Object gift = u64(row.getGiftId());
        Object issued = u64(row.getIssuedAtMs());
        String where = " WHERE " + GIFT_PK + " AND `issued_at_ms` = ?";
        switch (relay.action()) {
            case SETTLE -> execute("DELETE FROM " + REFUND_TABLE + where, shard, sender, gift, issued);
            // 先落新时刻、下一轮才按新时刻投：反过来的话进程在两步之间退出，行里还是旧时刻、对方却已按新时刻收下，这一行就再也删不掉
            case REISSUE -> execute("UPDATE " + REFUND_TABLE + " SET `issued_at_ms` = ?, `next_attempt_ms` = ?, `attempts` = 0" + where,
                    u64(now), u64(now), shard, sender, gift, issued);
            case RETRY -> execute("UPDATE " + REFUND_TABLE + " SET `next_attempt_ms` = ?, `attempts` = `attempts` + 1" + where
                    + " AND `next_attempt_ms` = ?", u64(now + backoffMs(row.getAttempts())), shard, sender, gift, issued,
                    u64(row.getNextAttemptMs()));
        }
    }

    private static void report(String what, Relay relay, String who, EnqueueResult enqueued, Exception failure, String advice) {
        if (relay.alarm()) {
            log.error("[PlayerInbox] {} needs attention {} result={} tip={}; {}", what, who, relay.result(), enqueued == null ? 0 : enqueued.tip(), advice);
        } else if ("error".equals(relay.result())) {
            log.error("[PlayerInbox] {} has no outcome this time, retrying with backoff {} tip={}", what, who, enqueued == null ? 0 : enqueued.tip(), failure);
        } else {
            log.info("[PlayerInbox] {} {} result={}", what, who, relay.result());
        }
    }

    // ================================================================ 撤回循环

    /** 一个分片里到期的撤回。revoke_due_ms 只在「已发起」时非 0，读到的都是还在撤回中的行。 */
    public List<player_inbox_gift_ledger_row> dueRevokes(int shard, long now) throws SQLException {
        List<player_inbox_gift_ledger_row> rows = due(player_inbox_gift_ledger_row.class,
                "`shard` = ? AND `revoke_due_ms` > 0 AND `revoke_due_ms` <= ? ORDER BY `revoke_due_ms` LIMIT ?", shard, u64(now), PER_SHARD_LIMIT);
        for (player_inbox_gift_ledger_row row : rows) {
            InboxSql.checkRowShard(row.getShard(), row.getSenderPlayerId());
        }
        return rows;
    }

    /** 处理一行已发起的撤回：到账收下了才把撤回投进受赠方的收件箱，再按结局落定这一行。 */
    public String relayRevoke(player_inbox_gift_ledger_row row) {
        long recipient = row.getRecipientPlayerId();
        Relay relay = null;
        EnqueueResult enqueued = null;
        Exception failure = null;
        try {
            relay = decideCredit(jdbc.read(Deadline.after(InboxMaintenanceStore.STATEMENT_BUDGET.toMillis()),
                    s -> receipt(s, recipient, PlayerInboxProducerKind.PLAYER_INBOX_PRODUCER_SCENE, row.getGiftId())));
            if (relay == null) {
                byte[] payload = CosmeticGiftRevokePayload.newBuilder().setGiftId(row.getGiftId()).setSenderPlayerId(row.getSenderPlayerId())
                        .setTargetKind(row.getTargetKind()).setTargetIdU32(row.getTargetIdU32()).setTargetIdStr(row.getTargetIdStr())
                        .setReason("payment_reversed").build().toByteArray();
                enqueued = inbox.enqueue(Deadline.after(RELAY_BUDGET.toMillis()), new EnqueueParams(recipient,
                        PlayerInboxMessageType.PLAYER_INBOX_MSG_COSMETIC_GIFT_REVOKE,
                        PlayerInboxProducerKind.PLAYER_INBOX_PRODUCER_INBOX_GIFT_REVOKE, row.getGiftId(), row.getRevokeIssuedAtMs(), payload,
                        row.getRevokeOperator(), row.getRevokeReason(), null));
            }
        } catch (SQLException | RuntimeException e) {
            failure = e;
        }
        long now = nowMs.getAsLong();
        if (relay == null) {
            relay = decide(enqueued, failure, "recipient_removed", row.getRevokeIssuedAtMs(), now);
        }
        metrics.giftRevokeRelay(relay.result());
        String who = "sender=" + Long.toUnsignedString(row.getSenderPlayerId()) + " gift=" + Long.toUnsignedString(row.getGiftId())
                + " recipient=" + Long.toUnsignedString(recipient) + " request_id=" + Long.toUnsignedString(row.getRevokeRequestId())
                + " attempts=" + Integer.toUnsignedString(row.getRevokeAttempts());
        try {
            settleRevoke(row, relay, now);
        } catch (SQLException | RuntimeException e) {
            log.error("[PlayerInbox] gift revoke result={} but updating the ledger failed {}; the next round tries again and the recipient's inbox answers DUPLICATE", relay.result(), who, e);
        }
        if (!"waiting_credit".equals(relay.result()) || row.getRevokeAttempts() == 0) { // 受赠方长期不上线时每 5 分钟轮到一次，只记第一次等待
            report("gift revoke", relay, who, enqueued, failure, relay.action() == Action.SETTLE
                    ? "moved to manual handling: check this gift's credit and revoke items"
                    : "row kept, retrying with backoff: check that enqueue-types lists COSMETIC_GIFT_REVOKE, that every scene consumes, and the clock");
        }
        return relay.result();
    }

    /**
     * 按到账条目决定撤回怎么走；null = 到账已收下，可以投撤回。只撤收下了的礼：还没执行的到账若之后因「已拥有」被拒收，先投的撤回会清掉
     * 受赠方本来就有的那件。
     */
    static Relay decideCredit(player_inbox_item_row credit) {
        if (credit == null || credit.getMsgType() != PlayerInboxMessageType.PLAYER_INBOX_MSG_COSMETIC_GIFT_CREDIT_VALUE) {
            return new Relay(Action.SETTLE, "credit_missing", true); // 台账与到账同一事务写、收据永久：缺了只可能是库被动过
        }
        return switch (InboxRules.stateOf(credit.getState())) {
            case PLAYER_INBOX_ITEM_APPLIED -> null;
            case PLAYER_INBOX_ITEM_PENDING -> new Relay(Action.RETRY, "waiting_credit", false);
            // 终结那一刻已同事务记下退款，礼没落到受赠方身上
            case PLAYER_INBOX_ITEM_REJECTED, PLAYER_INBOX_ITEM_VOIDED -> new Relay(Action.SETTLE, "not_needed", false);
            default -> new Relay(Action.SETTLE, "credit_unknown", true);
        };
    }

    /** 撤回的终局 → 台账状态。 */
    private static PlayerInboxGiftRevokeState settledState(String result) {
        return switch (result) {
            case "delivered", "duplicate" -> PlayerInboxGiftRevokeState.PLAYER_INBOX_GIFT_REVOKE_ISSUED;
            case "not_needed", "recipient_removed" -> PlayerInboxGiftRevokeState.PLAYER_INBOX_GIFT_REVOKE_NOT_NEEDED;
            default -> PlayerInboxGiftRevokeState.PLAYER_INBOX_GIFT_REVOKE_MANUAL; // credit_missing / credit_unknown / conflict
        };
    }

    private void settleRevoke(player_inbox_gift_ledger_row row, Relay relay, long now) throws SQLException {
        Object shard = row.getShard();
        Object sender = u64(row.getSenderPlayerId());
        Object gift = u64(row.getGiftId());
        Object request = u64(row.getRevokeRequestId());
        Object issued = u64(row.getRevokeIssuedAtMs());
        String where = " WHERE " + GIFT_PK + " AND `revoke_state` = ? AND `revoke_request_id` = ? AND `revoke_issued_at_ms` = ?";
        switch (relay.action()) {
            case SETTLE -> execute("UPDATE " + LEDGER_TABLE + " SET `revoke_state` = ?, `revoke_due_ms` = 0, `revoke_settled_ms` = ?" + where,
                    settledState(relay.result()).getNumber(), u64(now), shard, sender, gift, REQUESTED, request, issued);
            case REISSUE -> execute("UPDATE " + LEDGER_TABLE + " SET `revoke_issued_at_ms` = ?, `revoke_due_ms` = ?, `revoke_attempts` = 0" + where,
                    u64(now), u64(now), shard, sender, gift, REQUESTED, request, issued);
            case RETRY -> execute("UPDATE " + LEDGER_TABLE + " SET `revoke_due_ms` = ?, `revoke_attempts` = `revoke_attempts` + 1" + where
                    + " AND `revoke_due_ms` = ?", u64(now + backoffMs(row.getRevokeAttempts())), shard, sender, gift, REQUESTED, request, issued,
                    u64(row.getRevokeDueMs()));
        }
    }

    private static player_inbox_item_row receipt(Session s, long player, PlayerInboxProducerKind producer, long gift) throws SQLException {
        return InboxStore.readItemByRequest(s, InboxShards.rowShard(player), player, producer, gift);
    }

    // ================================================================ 运维发起（设计 §7.3）

    /**
     * 列出或发起一名送礼方的赠礼撤回；双人复核批准记录由运维面在调用之前核过。业务结论在 error_message，库故障抛出。
     * <ul>
     *   <li>演练：只读，回选中礼单的视图、计划与计划摘要，不看请求号；</li>
     *   <li>发起：锁住这名送礼方的全部台账行重算计划，与演练的摘要对不上 → ItemStateConflict 并附上新计划；一张可撤的都没有 → InvalidParameter
     *       （空计划留不下任何行，以后同号重放认不出它来过）；对得上才把计划内的行改成「已发起」，下一轮撤回循环就处理；</li>
     *   <li>同一请求号重放：计划恒是它第一次发起的那几行，不看时间窗、筛选和张数上限，一行不改。所以之后又送出的礼单进不了旧请求号。</li>
     * </ul>
     */
    public RevokeCosmeticGiftsResponse revokeCosmeticGifts(Deadline budget, RevokeCosmeticGiftsRequest request, String peer)
            throws SQLException {
        int invalid = validateRevoke(request);
        if (invalid != 0) {
            return RevokeCosmeticGiftsResponse.newBuilder().setErrorMessage(tip(invalid)).build();
        }
        long sender = request.getSenderPlayerId();
        if (request.getDryRun()) {
            return jdbc.read(budget, s -> {
                List<player_inbox_gift_ledger_row> selected = select(ledgerOf(s, sender, false), request);
                if (selected.size() > REVOKE_MAX_SELECTED) {
                    return RevokeCosmeticGiftsResponse.newBuilder().setErrorMessage(tip(InboxTips.INVALID_PARAMETER)).build();
                }
                RevokeCosmeticGiftsResponse.Builder out = plan(sender, notRequested(selected));
                for (player_inbox_gift_ledger_row row : selected) {
                    out.addGifts(view(s, row));
                }
                return out.build();
            });
        }
        if (!allowed.contains(PlayerInboxMessageType.PLAYER_INBOX_MSG_COSMETIC_GIFT_REVOKE)) {
            return RevokeCosmeticGiftsResponse.newBuilder().setErrorMessage(tip(InboxTips.DISABLED)).build();
        }
        RevokeCosmeticGiftsResponse outcome = jdbc.tx(budget, s -> {
            // 全部锁住，不只锁要撤的那几行：同一请求号的两次并发发起在这里排队，后到的读得到先提交的结果
            List<player_inbox_gift_ledger_row> all = ledgerOf(s, sender, true);
            List<player_inbox_gift_ledger_row> requested =
                    all.stream().filter(row -> row.getRevokeRequestId() == request.getRequestId()).toList();
            List<player_inbox_gift_ledger_row> selected = select(all, request);
            if (requested.isEmpty() && selected.size() > REVOKE_MAX_SELECTED) {
                return RevokeCosmeticGiftsResponse.newBuilder().setErrorMessage(tip(InboxTips.INVALID_PARAMETER)).build();
            }
            List<player_inbox_gift_ledger_row> planned = requested.isEmpty() ? notRequested(selected) : requested;
            RevokeCosmeticGiftsResponse.Builder out = plan(sender, planned);
            if (!out.getPlanDigest().equals(request.getExpectedPlanDigest())) {
                return out.setErrorMessage(tip(InboxTips.ITEM_STATE_CONFLICT)).build();
            }
            if (!requested.isEmpty()) {
                return out.build();
            }
            if (planned.isEmpty()) {
                return out.setErrorMessage(tip(InboxTips.INVALID_PARAMETER)).build();
            }
            Object now = u64(nowMs.getAsLong());
            for (player_inbox_gift_ledger_row row : planned) {
                InboxStore.requireOne(s.update("UPDATE " + LEDGER_TABLE + " SET `revoke_state` = ?, `revoke_request_id` = ?, `revoke_reason` = ?,"
                                + " `revoke_operator` = ?, `revoke_approver` = ?, `revoke_peer_addr` = ?, `revoke_requested_ms` = ?,"
                                + " `revoke_issued_at_ms` = ?, `revoke_due_ms` = ?, `revoke_attempts` = 0, `revoke_settled_ms` = 0 WHERE " + GIFT_PK
                                + " AND `revoke_state` = ?", REQUESTED, u64(request.getRequestId()), request.getReason(), request.getOperator(),
                        request.getApproval().getApprover(), peer, now, now, now, row.getShard(), u64(sender), u64(row.getGiftId()), NONE),
                        "request gift revoke");
            }
            return out.setNewlyRequested(planned.size()).build();
        });
        if (!outcome.hasErrorMessage()) {
            log.info("[PlayerInbox] gift revoke requested sender={} request_id={} planned={} newly_requested={} operator={} approver={} peer={}",
                    Long.toUnsignedString(sender), Long.toUnsignedString(request.getRequestId()), outcome.getPlannedGiftIdsCount(),
                    outcome.getNewlyRequested(), request.getOperator(), request.getApproval().getApprover(), peer);
        }
        return outcome;
    }

    private static int validateRevoke(RevokeCosmeticGiftsRequest r) {
        if (r.getSenderPlayerId() == 0
                || (r.getIssuedUntilMs() != 0 && Long.compareUnsigned(r.getIssuedUntilMs(), r.getIssuedSinceMs()) < 0)
                || r.getGiftIdsCount() > REVOKE_MAX_SELECTED || r.getGiftIdsList().contains(0L)) {
            return InboxTips.INVALID_PARAMETER;
        }
        if (r.getDryRun()) {
            return 0;
        }
        if (r.getRequestId() == 0 || r.getExpectedPlanDigest().isEmpty()) {
            return InboxTips.INVALID_PARAMETER;
        }
        int text = InboxRules.validateText(r.getOperator(), InboxRules.MAX_OPERATOR_BYTES, true);
        return text != 0 ? text : InboxRules.validateText(r.getReason(), InboxRules.MAX_REASON_BYTES, true);
    }

    /** 这名送礼方的全部台账行，按礼单号升序。只扫主键前缀，行数由每周送礼次数压着（一年几百行）。 */
    private static List<player_inbox_gift_ledger_row> ledgerOf(Session s, long sender, boolean lock) throws SQLException {
        return TABLES.findAll(s.connection(), player_inbox_gift_ledger_row.class, "`shard` = ? AND `sender_player_id` = ? ORDER BY `gift_id`"
                + (lock ? " FOR UPDATE" : ""), InboxShards.rowShard(sender), u64(sender));
    }

    /** 签发时间窗内的行（两端都含，止为 0 = 不设上限）；给了礼单号就只在其中选。 */
    private static List<player_inbox_gift_ledger_row> select(List<player_inbox_gift_ledger_row> rows, RevokeCosmeticGiftsRequest r) {
        return rows.stream().filter(row -> Long.compareUnsigned(row.getCreditIssuedAtMs(), r.getIssuedSinceMs()) >= 0
                && (r.getIssuedUntilMs() == 0 || Long.compareUnsigned(row.getCreditIssuedAtMs(), r.getIssuedUntilMs()) <= 0)
                && (r.getGiftIdsCount() == 0 || r.getGiftIdsList().contains(row.getGiftId()))).toList();
    }

    private static List<player_inbox_gift_ledger_row> notRequested(List<player_inbox_gift_ledger_row> rows) {
        return rows.stream().filter(row -> row.getRevokeState() == NONE).toList();
    }

    /** 计划内的礼单号（升序，库里读出就是这个序）与十六进制 sha256（固定前缀 ‖ 送礼方 ‖ 各礼单号，大端 8 字节）。 */
    private static RevokeCosmeticGiftsResponse.Builder plan(long sender, List<player_inbox_gift_ledger_row> planned) {
        List<Long> ids = planned.stream().map(player_inbox_gift_ledger_row::getGiftId).toList();
        return RevokeCosmeticGiftsResponse.newBuilder().addAllPlannedGiftIds(ids).setPlanDigest(planDigest(sender, ids));
    }

    static String planDigest(long sender, List<Long> ids) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(REVOKE_PLAN_DOMAIN.getBytes(StandardCharsets.UTF_8));
            digest.update(ByteBuffer.allocate(8).putLong(sender).array());
            for (long id : ids) {
                digest.update(ByteBuffer.allocate(8).putLong(id).array());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from the JDK", e);
        }
    }

    /** 台账行配上到账条目与撤回条目此刻的状态（普通读，只供运维查看）。 */
    private static PlayerInboxCosmeticGiftView view(Session s, player_inbox_gift_ledger_row row) throws SQLException {
        PlayerInboxCosmeticGiftView.Builder view = PlayerInboxCosmeticGiftView.newBuilder()
                .setGiftId(row.getGiftId()).setRecipientPlayerId(row.getRecipientPlayerId()).setTargetKind(row.getTargetKind())
                .setTargetIdU32(row.getTargetIdU32()).setTargetIdStr(row.getTargetIdStr()).setPaidDiamond(row.getPaidDiamond())
                .setCreditIssuedAtMs(row.getCreditIssuedAtMs()).setCreditedMs(row.getCreditedMs()).setRevokeStateValue(row.getRevokeState())
                .setRevokeRequestId(row.getRevokeRequestId()).setRevokeRequestedMs(row.getRevokeRequestedMs())
                .setRevokeOperator(row.getRevokeOperator()).setRevokeReason(row.getRevokeReason());
        player_inbox_item_row credit = receipt(s, row.getRecipientPlayerId(), PlayerInboxProducerKind.PLAYER_INBOX_PRODUCER_SCENE,
                row.getGiftId());
        if (credit != null) {
            view.setCreditStateValue(credit.getState());
        }
        if (row.getRevokeState() == PlayerInboxGiftRevokeState.PLAYER_INBOX_GIFT_REVOKE_ISSUED_VALUE) {
            player_inbox_item_row revoke = receipt(s, row.getRecipientPlayerId(),
                    PlayerInboxProducerKind.PLAYER_INBOX_PRODUCER_INBOX_GIFT_REVOKE, row.getGiftId());
            if (revoke != null) {
                view.setRevokeItemStateValue(revoke.getState());
            }
        }
        return view.build();
    }
}
