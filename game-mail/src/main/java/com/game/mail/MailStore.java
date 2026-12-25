package com.game.mail;

import static com.game.discovery.sql.AuthorityJdbc.u64;

import com.game.api.asset.MailGrants;
import com.game.api.proto.AssetBundle;
import com.game.api.proto.AssetOpRequest;
import com.game.api.proto.AssetOpResponse;
import com.game.api.proto.AssetOutcome;
import com.game.api.proto.AssetStream;
import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.common.workshard.WorkShard;
import com.game.discovery.asset.PendingClass;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.discovery.sql.AuthorityIds;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.player.store.asset.AssetLedgerRules;
import com.game.player.store.asset.AssetSeqState;
import com.game.player.store.asset.PersistedAssetLedger;
import com.game.proto.TipInfoMessage;
import com.game.proto.mail.*;
import com.game.table.AssetErrorTip;
import com.game.table.CommonErrorTip;
import com.game.table.MailErrorTip;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.function.IntPredicate;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 全局邮件权威：角色行→邮箱守卫→状态→操作账本的锁序；广播附件只认封存名单。 */
public final class MailStore {
    private static final Logger LOG = LoggerFactory.getLogger(MailStore.class);
    public static final class Reject extends RuntimeException {
        final int tip;
        Reject(int tip) {
            this.tip = tip;
        }
    }
    static final int INVALID = CommonErrorTip.common_error.kInvalidParameter_VALUE;
    static final int NOT_FOUND = MailErrorTip.mail_error.kMailNotFound_VALUE;
    static final int EXPIRED = MailErrorTip.mail_error.kMailExpired_VALUE;
    static final int CONFLICT = MailErrorTip.mail_error.kMailRequestConflict_VALUE;
    static final int FULL = MailErrorTip.mail_error.kMailRecipientBoxFull_VALUE;
    static final int PENDING = MailErrorTip.mail_error.kMailClaimPending_VALUE;
    static final int MANUAL = MailErrorTip.mail_error.kMailClaimManual_VALUE;
    static final int RECIPIENT_DELETED = MailErrorTip.mail_error.kMailRecipientDeleted_VALUE;
    /** 缺省活跃全服系统邮件上限（guild_id = 0）。 */
    public static final int DEFAULT_MAX_ACTIVE_SYSTEM_MAILS = 100;
    /** 缺省单帮活跃帮会邮件上限（guild_id > 0，按帮独立计数，对齐主仓缺口清单第 27 条）。 */
    public static final int DEFAULT_MAX_ACTIVE_GUILD_MAILS = 20;
    /** 邮件过期后再留多久才物理删除（玩家申诉、客服核对要看得到）。 */
    static final long EXPIRED_RETENTION_MS = 7L * 86_400_000;
    /** 终态资产指令保留多久。 */
    static final long TERMINAL_OP_RETENTION_MS = 30L * 86_400_000;
    /** 投递扫描一次最多取多少条；投过不足 {@link #FRESH_ATTEMPTS} 次的先取，反复失败的老行只补空位。 */
    private static final int DUE_LIMIT = 32;
    private static final int FRESH_ATTEMPTS = 3;
    /** 角色删除清理一批的上限：一条语句删多少行、逐行点删多少条（共享契约 role-purge）。 */
    static final int PURGE_ROWS = 500;
    static final int PURGE_STATEMENTS = 200;
    /** 未决指令的两组读数只看最该先投的这么多行：不随积压变慢。 */
    private static final int PENDING_SCAN_ROWS = 10_000;
    private final AuthorityJdbc sql;
    private final AuthorityIds ids;
    private final IntPredicate itemExists;
    private final LongSupplier clock;
    private final boolean partitioned;
    private final long actorPlayer;
    private final int maxActiveSystemMails;
    private final int maxActiveGuildMails;
    private static final String MC = "mail_id,owner_player_id,guild_id,kind,sender_kind,request_id,request_hash,title,body,attachments,"
                                     + "sent_ms,expire_ms,campaign_id,manifest_generation";
    /** 按 mail_id 定位之后才核的可见条件；实参依次是玩家、玩家、所在帮会（没有帮会传 0）。 */
    private static final String VISIBLE =
            "m.kind IN (1,2,3) AND (m.owner_player_id=? OR (m.owner_player_id=0 AND ((m.campaign_id>0 AND EXISTS (SELECT 1 FROM "
            + "mail_campaign_recipient q WHERE q.sender_kind=m.sender_kind AND q.campaign_id=m.campaign_id AND "
            + "q.manifest_generation=m.manifest_generation AND q.player_id=?)) OR (m.kind=2 AND m.campaign_id=0) OR (m.kind=3 AND "
            + "m.campaign_id=0 AND m.guild_id=?))))";
    /**
     * 开信箱只从候选出发：个人邮件、系统与本帮的广播、点名给他的活动、还没了结的领取，四路都有打头的索引，读多少行只看他自己的邮件，
     * 不随全库邮件数涨。候选只管「读哪些行」，看不看得见仍由 {@link #VISIBLE} 逐封核。实参见 {@link #inboxArgs}。
     */
    private static final String INBOX =
            " FROM (SELECT mail_id FROM mail_message WHERE owner_player_id=? AND guild_id=0 AND expire_ms>? "
            + "UNION SELECT mail_id FROM mail_message WHERE owner_player_id=0 AND guild_id IN (0,?) AND expire_ms>? "
            + "UNION SELECT mail_id FROM mail_campaign_recipient WHERE player_id=? AND expire_ms>? "
            + "UNION SELECT mail_id FROM mail_state WHERE player_id=? AND claim_state NOT IN (0,1,3)) v "
            + "JOIN mail_message m ON m.mail_id=v.mail_id LEFT JOIN mail_state t ON t.player_id=? AND t.mail_id=m.mail_id WHERE " + VISIBLE
            + " AND COALESCE(t.deleted_ms,0)=0 AND (m.expire_ms>? OR t.claim_state NOT IN (0,1,3))";
    public MailStore(AuthorityJdbc sql, AuthorityIds ids, IntPredicate itemExists, LongSupplier clock) {
        this(sql, ids, itemExists, clock, false);
    }
    /** @param partitioned 库里 {@code mail_state} / {@code mail_asset_op} 是否真分了区（TiDB 才有），后台扫描据此只读自己的分区 */
    public MailStore(AuthorityJdbc sql, AuthorityIds ids, IntPredicate itemExists, LongSupplier clock, boolean partitioned) {
        this(sql, ids, itemExists, clock, partitioned, 0, DEFAULT_MAX_ACTIVE_SYSTEM_MAILS, DEFAULT_MAX_ACTIVE_GUILD_MAILS);
    }
    public MailStore withBroadcastLimits(int maxActiveSystemMails, int maxActiveGuildMails) {
        if (maxActiveSystemMails <= 0 || maxActiveGuildMails <= 0) {
            throw new IllegalArgumentException("邮件活跃上限必须为正: system=" + maxActiveSystemMails + " guild=" + maxActiveGuildMails);
        }
        return new MailStore(sql, ids, itemExists, clock, partitioned, actorPlayer, maxActiveSystemMails, maxActiveGuildMails);
    }
    private MailStore(AuthorityJdbc sql, AuthorityIds ids, IntPredicate itemExists, LongSupplier clock,
                      boolean partitioned, long actorPlayer, int maxActiveSystemMails, int maxActiveGuildMails) {
        this.sql = sql;
        this.ids = ids;
        this.itemExists = itemExists;
        this.clock = clock;
        this.partitioned = partitioned;
        this.actorPlayer = actorPlayer;
        this.maxActiveSystemMails = maxActiveSystemMails;
        this.maxActiveGuildMails = maxActiveGuildMails;
    }
    // 请求视图显式保留队列受理时的原会话；实际领域事务首锁player验证，不能从当前角色反推身份。
    public MailStore forActor(SessionContext session) {
        require(session != null && session.getPlayerId() != 0 && !session.getAccount().isEmpty()
                        && session.getOwnerRevision() > 0, INVALID);
        return new MailStore(sql.forActor(session.getPlayerId(), session.getAccount(), session.getOwnerRevision()),
                ids, itemExists, clock, partitioned, session.getPlayerId(), maxActiveSystemMails, maxActiveGuildMails);
    }
    private void requireActor(long player) { require(actorPlayer == 0 || actorPlayer == player, INVALID); }
    public static int sender(String caller) {
        return switch (caller) {
            case "admin" -> 1;
            case "guild" -> 2;
            case "rank" -> 3;
            case "trade" -> 4;
            case "battle" -> 5;
            case "match" -> 6;
            default -> 0;
        };
    }
    private static void require(boolean condition, int tip) {
        if (!condition)
            throw new Reject(tip);
    }
    private static Object U(long value) {
        return u64(value);
    }
    private record Mail(long id, long owner, long guild, int kind, int sender, long request, String hash, String title, String body,
            byte[] attachments, long sent, long expire, long campaign, long generation) {}
    private record Receipt(long mailId, String hash, int kind) {}
    private record State(long read, long deleted, int claim, long op, long version, int reason) {}
    private static Mail mail(ResultSet r) throws SQLException {
        return new Mail(u64(r, 1), u64(r, 2), u64(r, 3), r.getInt(4), r.getInt(5), u64(r, 6), r.getString(7), r.getString(8),
                r.getString(9), r.getBytes(10), u64(r, 11), u64(r, 12), u64(r, 13), u64(r, 14));
    }
    private static State state(ResultSet r, int offset) throws SQLException {
        return new State(
                u64(r, offset), u64(r, offset + 1), r.getInt(offset + 2), u64(r, offset + 3), u64(r, offset + 4), r.getInt(offset + 5));
    }
    private static MailAttachments attachments(Mail m) throws SQLException {
        try {
            return MailAttachments.parseFrom(m.attachments);
        } catch (Exception e) {
            throw new SQLException("邮件附件无法解码", e);
        }
    }
    private static MailView view(Mail m, State s) throws SQLException {
        var b = MailView.newBuilder()
                        .setMailId(m.id)
                        .setKindValue(m.kind)
                        .setTitle(m.title)
                        .setBody(m.body)
                        .setSentMs(m.sent)
                        .setExpireMs(m.expire)
                        .setIsRead(s.read != 0)
                        .setClaimStateValue(s.claim)
                        .setAssetOpId(s.op)
                        .setAttachments(attachments(m));
        if (s.reason != 0)
            b.setClaimReason(TipInfoMessage.newBuilder().setId(s.reason));
        return b.build();
    }
    private void ensure(Deadline d, long player) throws SQLException {
        sql.tx(d, s -> {
            s.update("INSERT IGNORE INTO mail_box (player_id,created_ms) VALUES (?,?)", U(player), clock.getAsLong());
            return null;
        });
    }
    private static void lock(AuthorityJdbc.Session s, long player) throws SQLException {
        require(s.one("SELECT player_id FROM mail_box WHERE player_id=? FOR UPDATE", r -> u64(r, 1), U(player)) != null, CONFLICT);
    }
    /** 玩家当前所在帮会，没有为 0；与邮件读在同一事务（快照）里取，退帮之后立刻看不到帮会邮件。 */
    private static long guildOf(AuthorityJdbc.Session s, long player) throws SQLException {
        Long guild = s.one("SELECT guild_id FROM guild_member WHERE player_id=?", r -> u64(r, 1), U(player));
        return guild == null ? 0 : guild;
    }
    private static String cols() {
        return "m." + MC.replace(",", ",m.");
    }
    private static String stateCols() {
        return "COALESCE(t.read_ms,0),COALESCE(t.deleted_ms,0),COALESCE(t.claim_state,CASE WHEN LENGTH(m.attachments)>0 THEN 1 ELSE 0 END),"
               + "COALESCE(t.current_op_id,0),COALESCE(t.claim_version,0),COALESCE(t.reason_tip_id,0)";
    }
    private static Object[] inboxArgs(long player, long guild, long now) {
        Object p = U(player), g = U(guild);
        return new Object[] {p, now, g, now, p, now, p, p, p, p, g, now};
    }
    /** 附件还没领完，不能当垃圾删：没领的看有没有过期，在途与待人工的一律算。 */
    private static boolean attachmentPending(int claim, long expire, long now) {
        return claim == 1 ? expire > now : claim != 0 && claim != 3;
    }

    public SendMailResponse send(String caller, int kind, SendMailRequest in, Deadline d) throws SQLException {
        require(sender(caller) != 0 && sender(caller) == in.getSenderKind() && in.getRequestId() != 0 && !in.getTitle().isBlank()
                        && in.getTitle().codePointCount(0, in.getTitle().length()) <= 128
                        && in.getBody().codePointCount(0, in.getBody().length()) <= 4096 && in.getUnknownFields().asMap().isEmpty(),
                INVALID);
        String hash = ServiceCallSignatures.digest(in);
        // 判重在当前时钟和配表校验之前，旧成功不能被过期/满箱重判。
        SendMailResponse existing = findExistingSend(d, in.getSenderKind(), in.getRequestId(), kind, hash);
        if (existing != null) {
            return existing;
        }
        try {
            MailGrants.bundle(in.getAttachments(), itemExists);
        } catch (IllegalArgumentException invalid) {
            throw new Reject(MailErrorTip.mail_error.kMailAttachmentInvalid_VALUE);
        }
        byte[] payload = in.getAttachments().toByteArray();
        long now = clock.getAsLong(), expire = in.getExpireMs() == 0 ? now + 30L * 86400000 : in.getExpireMs();
        require(expire > now && expire - now <= 30L * 86400000, INVALID);
        boolean campaign = kind != 1 && payload.length > 0;
        if (kind == 1)
            require(in.getRecipientPlayerId() != 0 && in.getGuildId() == 0, INVALID);
        else if (kind == 2)
            require(caller.equals("admin") && in.getRecipientPlayerId() == 0 && in.getGuildId() == 0, INVALID);
        else if (kind == 3)
            require(caller.equals("guild") && in.getRecipientPlayerId() == 0 && in.getGuildId() != 0, INVALID);
        else
            throw new Reject(INVALID);
        if (campaign)
            require(in.getCampaignId() != 0 && in.getManifestGeneration() != 0 && in.getExpectedRecipientCount() > 0
                            && in.getExpectedRecipientCount() <= 1000000 && in.getExpectedShardCount() > 0
                            && in.getExpectedShardCount() <= 10000 && in.getManifestHash().matches("[0-9a-f]{64}"),
                    INVALID);
        else
            require(in.getCampaignId() == 0 && in.getManifestGeneration() == 0 && in.getExpectedRecipientCount() == 0
                            && in.getExpectedShardCount() == 0 && in.getManifestHash().isEmpty(),
                    INVALID);
        long id = ids.next(d);
        // 个人邮件锁玩家邮箱行，系统邮件锁 0 号行，帮会邮件锁高位互斥空间（与玩家号 1..2^63-1 及 0 永不相交）实现按帮独立限流。
        long guard = kind == 1 ? in.getRecipientPlayerId() : (kind == 3 ? (Long.MIN_VALUE | in.getGuildId()) : 0L);
        if (kind != 1)
            ensure(d, guard);
        var approval = in.getApproval();
        try {
            return sql.tx(d, s -> {
                if (kind == 1) {
                    // 与删角在角色行上互斥：角色已删回 17011（榜奖、系统发奖按终态放弃），不建邮箱行；在删角之前提交的信由注销清理收走。
                    require(s.one("SELECT player_id FROM player WHERE player_id=? FOR UPDATE", r -> u64(r, 1), U(guard)) != null,
                            RECIPIENT_DELETED);
                    s.update("INSERT IGNORE INTO mail_box (player_id,created_ms) VALUES (?,?)", U(guard), now);
                }
                lock(s, guard);
                var receipt = findReceipt(s, in.getSenderKind(), in.getRequestId());
                if (receipt != null) {
                    return duplicateOrConflict(receipt, kind, hash);
                }
                var previous = s.one("SELECT " + MC + " FROM mail_message WHERE sender_kind=? AND request_id=?", MailStore::mail,
                        in.getSenderKind(), U(in.getRequestId()));
                if (previous != null) {
                    return duplicateOrConflict(s, previous, kind, hash);
                }
                long count;
                int limit;
                if (kind == 1) {
                    count = s.count("SELECT COUNT(*) FROM mail_message m JOIN mail_state t ON t.mail_id=m.mail_id AND t.player_id=? "
                                    + "WHERE m.owner_player_id=? AND t.deleted_ms=0 AND (m.expire_ms>? OR t.claim_state NOT IN (0,1,3))",
                            U(guard), U(guard), now);
                    limit = 200;
                } else if (kind == 3) {
                    count = s.count("SELECT COUNT(*) FROM mail_message WHERE owner_player_id=0 AND guild_id=? AND kind IN (0,3) AND expire_ms>?",
                            U(in.getGuildId()), now);
                    limit = maxActiveGuildMails;
                } else {
                    count = s.count("SELECT COUNT(*) FROM mail_message WHERE owner_player_id=0 AND guild_id=0 AND kind IN (0,2) AND expire_ms>?",
                            now);
                    limit = maxActiveSystemMails;
                }
                require(count < limit, FULL);
                // 发件判重收据与非活动邮件同事务写入，过期清理不删，确保清理后重试仍命中原 mail_id 绝不重复发物。
                if (!campaign) {
                    s.update("INSERT INTO mail_request_receipt (sender_kind,request_id,mail_id,request_hash,kind,created_ms,"
                             + "approval_id,proposer,approver) VALUES (?,?,?,?,?,?,?,?,?)",
                            in.getSenderKind(), U(in.getRequestId()), U(id), hash, kind, now,
                            approval.getApprovalId(), approval.getProposer(), approval.getApprover());
                }
                s.update("INSERT INTO mail_message (" + MC + ",approval_id,proposer,approver,work_shard) VALUES "
                                 + "(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        U(id), U(in.getRecipientPlayerId()),
                        U(in.getGuildId()), campaign ? 0 : kind, in.getSenderKind(), U(in.getRequestId()), hash, in.getTitle(), in.getBody(),
                        payload, now, expire, U(in.getCampaignId()), U(in.getManifestGeneration()),
                        approval.getApprovalId(), approval.getProposer(), approval.getApprover(), WorkShard.shardOf(id));
                if (kind == 1)
                    s.update("INSERT INTO mail_state "
                             + "(player_id,mail_id,read_ms,deleted_ms,claim_state,current_op_id,claim_version,reason_tip_id,updated_ms) VALUES "
                             + "(?,?,0,0,?,0,0,0,?)",
                            U(guard), U(id), payload.length == 0 ? 0 : 1, now);
                if (campaign)
                    s.update("INSERT INTO mail_campaign "
                             + "(sender_kind,campaign_id,manifest_generation,mail_id,request_id,producer,request_hash,title,body,attachments,"
                             + "expire_ms,expected_recipient_count,expected_shard_count,manifest_hash,state,created_ms,sealed_ms,kind,guild_id,"
                             + "approval_id,proposer,approver) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,1,?,0,?,?,?,?,?)",
                            in.getSenderKind(), U(in.getCampaignId()), U(in.getManifestGeneration()), U(id), U(in.getRequestId()), caller, hash,
                            in.getTitle(), in.getBody(), payload, expire, U(in.getExpectedRecipientCount()), in.getExpectedShardCount(),
                            in.getManifestHash(), now, kind, U(in.getGuildId()),
                            approval.getApprovalId(), approval.getProposer(), approval.getApprover());
                return SendMailResponse.newBuilder().setMailId(id).build();
            });
        } catch (SQLException e) {
            if (isDuplicateKey(e)) {
                SendMailResponse concurrent = findExistingSend(d, in.getSenderKind(), in.getRequestId(), kind, hash);
                if (concurrent != null) {
                    return concurrent;
                }
                if (campaign) {
                    throw new Reject(CONFLICT);
                }
            }
            throw e;
        }
    }

    private static Receipt findReceipt(AuthorityJdbc.Session s, int senderKind, long requestId) throws SQLException {
        return s.one("SELECT mail_id,request_hash,kind FROM mail_request_receipt WHERE sender_kind=? AND request_id=?",
                r -> new Receipt(u64(r, 1), r.getString(2), r.getInt(3)), senderKind, U(requestId));
    }

    private static SendMailResponse duplicateOrConflict(Receipt receipt, int kind, String hash) {
        require(receipt.hash.equals(hash) && receipt.kind == kind, CONFLICT);
        return SendMailResponse.newBuilder().setMailId(receipt.mailId).setDuplicated(true).build();
    }

    private SendMailResponse findExistingSend(Deadline d, int senderKind, long requestId, int kind, String hash) throws SQLException {
        return sql.read(d, s -> {
            var receipt = findReceipt(s, senderKind, requestId);
            if (receipt != null) {
                return duplicateOrConflict(receipt, kind, hash);
            }
            var old = s.one("SELECT " + MC + " FROM mail_message WHERE sender_kind=? AND request_id=?",
                    MailStore::mail, senderKind, U(requestId));
            return old == null ? null : duplicateOrConflict(s, old, kind, hash);
        });
    }

    private static SendMailResponse duplicateOrConflict(AuthorityJdbc.Session s, Mail old, int kind, String hash) throws SQLException {
        int oldKind = old.kind;
        if (oldKind == 0) {
            Integer campaignKind = s.one("SELECT kind FROM mail_campaign WHERE sender_kind=? AND campaign_id=? AND manifest_generation=?",
                    r -> r.getInt(1), old.sender, U(old.campaign), U(old.generation));
            oldKind = campaignKind == null ? 0 : campaignKind;
        }
        require(old.hash.equals(hash) && oldKind == kind, CONFLICT);
        return SendMailResponse.newBuilder().setMailId(old.id).setDuplicated(true).build();
    }
    static String sha(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
    private record Campaign(long mail, String producer, long expected, int shards, String hash, int state, long expire, int kind) {}
    private static Campaign campaign(AuthorityJdbc.Session s, int sender, long id, long generation) throws SQLException {
        var c = s.one("SELECT mail_id,producer,expected_recipient_count,expected_shard_count,manifest_hash,state,expire_ms,kind FROM "
                      + "mail_campaign WHERE sender_kind=? AND campaign_id=? AND manifest_generation=? FOR UPDATE",
                r
                -> new Campaign(u64(r, 1), r.getString(2), u64(r, 3), r.getInt(4), r.getString(5), r.getInt(6), u64(r, 7), r.getInt(8)),
                sender, U(id), U(generation));
        require(c != null, NOT_FOUND);
        return c;
    }
    private record ShardRecord(String hash, int count) {}

    private static boolean isDuplicateKey(SQLException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.sql.SQLIntegrityConstraintViolationException) {
                return true;
            }
            if (t instanceof SQLException sqlEx) {
                if (sqlEx.getErrorCode() == 1062 || "23000".equals(sqlEx.getSQLState()) || "23505".equals(sqlEx.getSQLState())) {
                    return true;
                }
                SQLException next = sqlEx.getNextException();
                if (next != null && next != sqlEx && isDuplicateKey(next)) {
                    return true;
                }
            }
        }
        return false;
    }

    public ImportMailRecipientsResponse importRecipients(String caller, ImportMailRecipientsRequest in, Deadline d) throws SQLException {
        require(sender(caller) == in.getSenderKind() && in.getCampaignId() != 0 && in.getManifestGeneration() != 0
                        && in.getPlayerIdsCount() > 0 && in.getPlayerIdsCount() <= 1000,
                INVALID);
        var recipients = new TreeSet<Long>(Long::compareUnsigned);
        recipients.addAll(in.getPlayerIdsList());
        require(!recipients.contains(0L), INVALID);
        StringBuilder text = new StringBuilder();
        recipients.forEach(id -> text.append(Long.toUnsignedString(id)).append('\n'));
        String hash = sha(text.toString());
        return sql.tx(d, s -> {
            var c = campaign(s, in.getSenderKind(), in.getCampaignId(), in.getManifestGeneration());
            require(c.producer.equals(caller) && Integer.compareUnsigned(in.getShardIndex(), c.shards) < 0, INVALID);
            var old = s.one("SELECT shard_hash,recipient_count FROM mail_campaign_shard WHERE sender_kind=? AND campaign_id=? AND "
                            + "manifest_generation=? AND shard_index=?",
                    r -> new ShardRecord(r.getString(1), r.getInt(2)),
                    in.getSenderKind(), U(in.getCampaignId()), U(in.getManifestGeneration()), in.getShardIndex());
            if (old != null) {
                require(old.hash().equals(hash) && old.count() == recipients.size(), CONFLICT);
                return ImportMailRecipientsResponse.newBuilder().setImportedCount(recipients.size()).setDuplicated(true).build();
            }
            require(c.state == 1, CONFLICT);
            long imported = s.count(
                    "SELECT COALESCE(SUM(recipient_count),0) FROM mail_campaign_shard WHERE sender_kind=? AND campaign_id=? AND "
                    + "manifest_generation=?",
                    in.getSenderKind(), U(in.getCampaignId()), U(in.getManifestGeneration()));
            require(imported + recipients.size() <= c.expected, INVALID);
            // 一片一条多行 INSERT（禁用 INSERT IGNORE / ON DUPLICATE KEY UPDATE），唯一键冲突即转 CONFLICT 整笔回滚。
            StringBuilder insertSql = new StringBuilder(
                    "INSERT INTO mail_campaign_recipient "
                    + "(sender_kind,campaign_id,manifest_generation,player_id,shard_index,mail_id,expire_ms) VALUES ");
            Object[] params = new Object[recipients.size() * 7];
            int idx = 0;
            Object cid = U(in.getCampaignId());
            Object gen = U(in.getManifestGeneration());
            for (long player : recipients) {
                if (idx > 0) {
                    insertSql.append(',');
                }
                insertSql.append("(?,?,?,?,?,?,?)");
                params[idx++] = in.getSenderKind();
                params[idx++] = cid;
                params[idx++] = gen;
                params[idx++] = U(player);
                params[idx++] = in.getShardIndex();
                params[idx++] = U(c.mail);
                params[idx++] = c.expire;
            }
            try {
                s.update(insertSql.toString(), params);
            } catch (SQLException e) {
                if (isDuplicateKey(e)) {
                    throw new Reject(CONFLICT);
                }
                throw e;
            }
            s.update("INSERT INTO mail_campaign_shard (sender_kind,campaign_id,manifest_generation,shard_index,shard_hash,recipient_count) "
                     + "VALUES (?,?,?,?,?,?)",
                    in.getSenderKind(), cid, gen, in.getShardIndex(), hash, recipients.size());
            return ImportMailRecipientsResponse.newBuilder().setImportedCount(recipients.size()).build();
        });
    }
    public SendMailResponse seal(String caller, SealMailCampaignRequest in, Deadline d) throws SQLException {
        require(sender(caller) == in.getSenderKind() && in.getCampaignId() != 0 && in.getManifestGeneration() != 0, INVALID);
        return sql.tx(d, s -> {
            var c = campaign(s, in.getSenderKind(), in.getCampaignId(), in.getManifestGeneration());
            require(c.producer.equals(caller), INVALID);
            if (c.state == 2)
                return SendMailResponse.newBuilder().setMailId(c.mail).setDuplicated(true).build();
            require(c.expire > clock.getAsLong(), EXPIRED);
            var shards = s.list("SELECT shard_index,shard_hash,recipient_count FROM mail_campaign_shard WHERE sender_kind=? AND "
                                + "campaign_id=? AND manifest_generation=? ORDER BY shard_index",
                    r
                    -> r.getInt(1) + ":" + r.getString(2) + ":" + r.getInt(3),
                    in.getSenderKind(), U(in.getCampaignId()), U(in.getManifestGeneration()));
            require(shards.size() == c.shards, CONFLICT);
            StringBuilder manifest = new StringBuilder("v1\n");
            long count = 0;
            for (int i = 0; i < shards.size(); i++) {
                String value = shards.get(i);
                require(value.startsWith(i + ":"), CONFLICT);
                count += Long.parseLong(value.substring(value.lastIndexOf(':') + 1));
                manifest.append(value).append('\n');
            }
            require(count == c.expected && sha(manifest.toString()).equals(c.hash)
                            && s.count("SELECT COUNT(*) FROM mail_campaign_recipient WHERE sender_kind=? AND campaign_id=? AND "
                                       + "manifest_generation=?",
                                       in.getSenderKind(), U(in.getCampaignId()), U(in.getManifestGeneration()))
                                    == count,
                    CONFLICT);
            s.update("UPDATE mail_message SET kind=?,sent_ms=? WHERE mail_id=? AND kind=0", c.kind, clock.getAsLong(), U(c.mail));
            s.update("UPDATE mail_campaign SET state=2,sealed_ms=? WHERE sender_kind=? AND campaign_id=? AND manifest_generation=?",
                    clock.getAsLong(), in.getSenderKind(), U(in.getCampaignId()), U(in.getManifestGeneration()));
            return SendMailResponse.newBuilder().setMailId(c.mail).build();
        });
    }
    public ListMailsResponse list(long player, ListMailsRequest in, Deadline d) throws SQLException {
        requireActor(player);
        require(player != 0, INVALID);
        int limit = in.getLimit() == 0 ? 50 : (int) Math.min(100, Integer.toUnsignedLong(in.getLimit()));
        long now = clock.getAsLong();
        return sql.snapshot(d, s -> {
            Object[] inbox = inboxArgs(player, guildOf(s, player), now);
            var result = ListMailsResponse.newBuilder().setServerNowMs(now);
            var counts = s.one("SELECT /*+ INL_JOIN(m) */ COALESCE(SUM(CASE WHEN COALESCE(t.read_ms,0)=0 THEN 1 ELSE 0 END),0),"
                            + "COALESCE(SUM(CASE WHEN m.expire_ms>" + now
                            + " AND COALESCE(t.claim_state,CASE WHEN LENGTH(m.attachments)>0 THEN 1 ELSE 0 END)=1 THEN 1 ELSE 0 END),0)" + INBOX,
                    r -> new int[] {r.getInt(1), r.getInt(2)}, inbox);
            result.setUnreadCount(counts[0]).setClaimableCount(counts[1]);
            var values = new ArrayList<>(Arrays.asList(inbox));
            String query = "SELECT /*+ INL_JOIN(m) */ " + cols() + "," + stateCols() + INBOX;
            if (in.getBeforeMailId() != 0) {
                Long before = s.one("SELECT sent_ms FROM mail_message WHERE mail_id=?", r -> u64(r, 1), U(in.getBeforeMailId()));
                if (before == null)
                    return result.build(); // 上一页最后一封已被清理：这一页算空，客户端重新打开从头列
                query += " AND (m.sent_ms<? OR (m.sent_ms=? AND m.mail_id<?))";
                values.addAll(List.of(before, before, U(in.getBeforeMailId())));
            }
            query += " ORDER BY m.sent_ms DESC,m.mail_id DESC LIMIT ?";
            values.add(limit + 1);
            var views = s.list(query, r -> view(mail(r), state(r, 15)), values.toArray());
            for (int i = 0; i < Math.min(limit, views.size()); i++) result.addMails(views.get(i));
            if (views.size() > limit)
                result.setNextBeforeMailId(views.get(limit - 1).getMailId());
            return result.build();
        });
    }
    private record Locked(Mail mail, State state) {}
    private Locked materialize(AuthorityJdbc.Session s, long player, long guild, long id, long now) throws SQLException {
        var m = s.one("SELECT " + cols() + " FROM mail_message m WHERE m.mail_id=? AND " + VISIBLE, MailStore::mail, U(id), U(player),
                U(player), U(guild));
        require(m != null, NOT_FOUND);
        var state = s.one("SELECT read_ms,deleted_ms,claim_state,current_op_id,claim_version,reason_tip_id FROM mail_state WHERE "
                          + "player_id=? AND mail_id=? FOR UPDATE",
                r -> state(r, 1), U(player), U(id));
        if (state == null) {
            require(m.expire > now, EXPIRED);
            state = new State(0, 0, m.attachments.length == 0 ? 0 : 1, 0, 0, 0);
            s.update("INSERT INTO mail_state "
                     + "(player_id,mail_id,read_ms,deleted_ms,claim_state,current_op_id,claim_version,reason_tip_id,updated_ms) VALUES "
                     + "(?,?,0,0,?,0,0,0,?)",
                    U(player), U(id), state.claim, now);
        }
        require(state.deleted == 0, NOT_FOUND);
        return new Locked(m, state);
    }
    public ReadMailResponse read(long player, ReadMailRequest in, Deadline d) throws SQLException {
        requireActor(player);
        require(player != 0 && in.getMailId() != 0, INVALID);
        ensure(d, player);
        return sql.tx(d, s -> {
            lock(s, player);
            var v = materialize(s, player, guildOf(s, player), in.getMailId(), clock.getAsLong());
            require(v.mail.expire > clock.getAsLong() || (v.state.claim != 0 && v.state.claim != 1 && v.state.claim != 3), EXPIRED);
            s.update("UPDATE mail_state SET read_ms=CASE WHEN read_ms=0 THEN ? ELSE read_ms END,updated_ms=? WHERE player_id=? AND mail_id=?",
                    clock.getAsLong(), clock.getAsLong(), U(player), U(in.getMailId()));
            return ReadMailResponse.newBuilder()
                    .setMail(view(v.mail, new State(clock.getAsLong(), 0, v.state.claim, v.state.op, v.state.version, v.state.reason)))
                    .build();
        });
    }
    public DeleteMailsResponse delete(long player, List<Long> ids, boolean clear, Deadline d) throws SQLException {
        requireActor(player);
        require(player != 0 && (clear || (!ids.isEmpty() && ids.size() <= 100)), INVALID);
        ensure(d, player);
        long now = clock.getAsLong();
        return sql.tx(d, s -> {
            lock(s, player);
            long guild = guildOf(s, player);
            var out = DeleteMailsResponse.newBuilder();
            if (clear) {
                clearRead(s, player, guild, now, out);
                return out.build();
            }
            for (long id : new LinkedHashSet<>(ids)) {
                if (id == 0)
                    continue;
                try {
                    var v = materialize(s, player, guild, id, now);
                    if (attachmentPending(v.state.claim, v.mail.expire, now)) {
                        out.addProtectedMailIds(id);
                        continue;
                    }
                    s.update("UPDATE mail_state SET deleted_ms=?,updated_ms=? WHERE player_id=? AND mail_id=?", now, now, U(player), U(id));
                    out.addDeletedMailIds(id);
                } catch (Reject reject) {
                    if (reject.tip != NOT_FOUND && reject.tip != EXPIRED)
                        throw reject;
                }
            }
            return out.build();
        });
    }
    /** 一键清空已读：读一条、写一条，不逐封往返。附件没领完的留下并报给客户端。 */
    private static void clearRead(AuthorityJdbc.Session s, long player, long guild, long now, DeleteMailsResponse.Builder out)
            throws SQLException {
        for (long[] row : s.list("SELECT /*+ INL_JOIN(m) */ m.mail_id,t.claim_state,m.expire_ms" + INBOX
                        + " AND t.read_ms>0 ORDER BY m.mail_id LIMIT 1000",
                r -> new long[] {u64(r, 1), r.getInt(2), u64(r, 3)}, inboxArgs(player, guild, now))) {
            if (attachmentPending((int) row[1], row[2], now))
                out.addProtectedMailIds(row[0]);
            else
                out.addDeletedMailIds(row[0]);
        }
        if (out.getDeletedMailIdsCount() == 0)
            return;
        List<Object> values = new ArrayList<>(List.of(now, now, U(player)));
        out.getDeletedMailIdsList().forEach(id -> values.add(U(id)));
        s.update("UPDATE mail_state SET deleted_ms=?,updated_ms=? WHERE player_id=? AND mail_id IN ("
                        + String.join(",", Collections.nCopies(out.getDeletedMailIdsCount(), "?")) + ")",
                values.toArray());
    }
    public MailActionResult claim(long player, long id, Deadline d) throws SQLException {
        requireActor(player);
        require(player != 0 && id != 0, INVALID);
        ensure(d, player);
        long op = ids.next(d), now = clock.getAsLong();
        return sql.tx(d, s -> {
            lock(s, player);
            var v = materialize(s, player, guildOf(s, player), id, now);
            var result = MailActionResult.newBuilder().setMailId(id).setClaimStateValue(v.state.claim).setAssetOpId(v.state.op);
            if (v.state.claim != 1)
                return result.build();
            require(v.mail.expire > now, EXPIRED);
            require(v.state.version != -1L, CONFLICT);
            s.update("INSERT IGNORE INTO mail_player_op_seq (player_id,stream,next_seq,updated_ms,epoch) VALUES (?,5,1,?,?)", U(player),
                    now, now);
            long[] seq = s.one("SELECT next_seq,epoch FROM mail_player_op_seq WHERE player_id=? AND stream=5 FOR UPDATE",
                    r -> new long[] {u64(r, 1), u64(r, 2)}, U(player));
            require(seq != null && seq[0] != 0 && seq[0] != -1L, CONFLICT);
            long[] pending = s.one("SELECT COUNT(*),COALESCE(MIN(seq),0) FROM mail_asset_op WHERE player_id=? AND stream=5 AND "
                                   + "stream_epoch=? AND status IN (1,4)",
                    r -> new long[] {r.getLong(1), u64(r, 2)}, U(player), U(seq[1]));
            require(pending[0] < AssetLedgerRules.MAX_PENDING
                    && (pending[0] == 0 || Long.compareUnsigned(seq[0] - pending[1], AssetLedgerRules.MAX_SPAN) < 0), PENDING);
            // SYSTEM_CREDIT是mail唯一所有者；原附件→原操作的映射和状态推进同事务。
            byte[] bundle = MailGrants.bundle(attachments(v.mail), itemExists).toByteArray();
            s.update("INSERT INTO mail_asset_op "
                     + "(op_id,player_id,stream,seq,stream_epoch,mail_id,claim_version,status,payload,tx_type,attempts,next_attempt_ms,"
                     + "lease_until_ms,lease_token,last_outcome,last_reason,durable,reason_tip_id,created_ms,updated_ms,last_send_ms,"
                     + "resolved_by,resolve_reason) VALUES (?,?,5,?,?,?,?,1,?,2,0,?,0,0,0,0,0,0,?,?,0,'','')",
                    U(op), U(player), U(seq[0]), U(seq[1]), U(id), U(v.state.version + 1), bundle, now, now, now);
            s.update("UPDATE mail_player_op_seq SET next_seq=?,updated_ms=? WHERE player_id=? AND stream=5", U(seq[0] + 1), now, U(player));
            require(s.update("UPDATE mail_state SET "
                             + "claim_state=2,current_op_id=?,claim_version=?,reason_tip_id=0,"
                             + "read_ms=CASE WHEN read_ms=0 THEN ? ELSE read_ms END,updated_ms=? "
                             + "WHERE player_id=? AND mail_id=? AND claim_state=1 AND claim_version=?",
                            U(op), U(v.state.version + 1), now, now, U(player), U(id), U(v.state.version))
                            == 1,
                    CONFLICT);
            return result.setClaimStateValue(2).setAssetOpId(op).setErrorMessage(TipInfoMessage.newBuilder().setId(PENDING)).build();
        });
    }
    public record Operation(long id, long player, long mail, long version, long seq, long epoch, byte[] bundle, long token) {
        public AssetOpRequest request() throws SQLException {
            try {
                return AssetOpRequest.newBuilder()
                        .setPlayerId(player)
                        .setStream(AssetStream.ASSET_STREAM_SYSTEM_CREDIT)
                        .setSeq(seq)
                        .setStreamEpoch(epoch)
                        .setCorrelationId(id)
                        .setTxType(2)
                        .setBundle(AssetBundle.parseFrom(bundle))
                        .build();
            } catch (Exception e) {
                throw new SQLException("邮件操作载荷无法解码", e);
            }
        }
    }
    /** 资产指令的完整主键：表按玩家号分区，领取、重排、终结都带上它才只读一个分区。 */
    public record OpKey(long id, long player) {}

    private static OpKey opKey(ResultSet r) throws SQLException {
        return new OpKey(u64(r, 1), u64(r, 2));
    }

    /** 本副本负责的片里到期该投的指令，分片条件放在 LIMIT 之前；投过不足 {@link #FRESH_ATTEMPTS} 次的先取，反复失败的老行只补空位。 */
    public List<OpKey> due(Deadline d, long now, WorkShard.SqlFilter owned) throws SQLException {
        if (owned.isNone())
            return List.of();
        String scan = "SELECT op_id,player_id FROM " + owned.from("mail_asset_op", MailTables.PARTITION_COLUMN, partitioned) + " WHERE "
                + owned.sql() + " AND status=1 AND next_attempt_ms<=? AND lease_until_ms<? AND attempts";
        String order = "? ORDER BY next_attempt_ms,op_id LIMIT ?";
        return sql.read(d, s -> {
            // 两段是两次独立的读，之间 attempts 可能跨过分界，同一行两段都出现，按主键去重。
            var keys = new LinkedHashSet<>(s.list(scan + "<" + order, MailStore::opKey, owned.argsThen(now, now, FRESH_ATTEMPTS, DUE_LIMIT)));
            if (keys.size() < DUE_LIMIT)
                keys.addAll(s.list(scan + ">=" + order, MailStore::opKey,
                        owned.argsThen(now, now, FRESH_ATTEMPTS, DUE_LIMIT - keys.size())));
            return List.copyOf(keys);
        });
    }

    /** 一类未决指令的行数与最老一条的建立时刻。 */
    public record PendingGroup(PendingClass pendingClass, long rows, long oldestCreatedMs) {}

    /** 未决指令按没终结的原因归类，没有行的类不回。全库口径的指标，有意读全部分区；只看最该先投的一段，不随积压变慢。 */
    public List<PendingGroup> pendingByClass(Deadline d) throws SQLException {
        return sql.read(d, s -> s.list("SELECT pending_class,COUNT(*),MIN(created_ms) FROM (SELECT created_ms,"
                        + PendingClass.sqlCase(AssetErrorTip.asset_error.kAssetPlayerNotHere_VALUE) + " AS pending_class FROM mail_asset_op "
                        + "WHERE status=1 ORDER BY next_attempt_ms,op_id LIMIT ?) head GROUP BY pending_class",
                r -> new PendingGroup(PendingClass.values()[r.getInt(1)], r.getLong(2), u64(r, 3)), PENDING_SCAN_ROWS));
    }

    /** 一批过期清理的结果：删掉的邮件与领取记录行数，以及没写到期时间、永远清不掉的坏行数（只计数）。 */
    public record Swept(int mails, int states, long invalid) {}

    /** 过期满保留期、没有在途或待人工的领取、没有未终结的资产指令，才可以物理删除；活动邮件是发奖凭据，不归这里清。实参是保留期截止时刻。 */
    private static final String CLEANABLE = "m.expire_ms>0 AND m.expire_ms<? AND m.campaign_id=0 AND m.kind IN (1,2,3)";

    /**
     * 清一批过期邮件，片号列取自邮件号。删掉的行（邮件加领取记录）不超过 {@code limit}，全服信的领取记录可以很多，分几批删完才删邮件本身；
     * 每封一个事务，删前锁住邮件行再核一遍。发件判重收据永不删，否则上游重试会重复发物。
     */
    public Swept cleanupExpired(Deadline d, long now, int limit, WorkShard.SqlFilter owned) throws SQLException {
        if (owned.isNone())
            return new Swept(0, 0, 0);
        long cutoff = now - EXPIRED_RETENTION_MS;
        var expired = sql.read(d, s -> s.list("SELECT m.mail_id,m.owner_player_id FROM mail_message m WHERE " + owned.sql() + " AND " + CLEANABLE
                        + " AND NOT EXISTS (SELECT 1 FROM mail_state t WHERE t.mail_id=m.mail_id AND t.claim_state NOT IN (0,1,3))"
                        + " AND NOT EXISTS (SELECT 1 FROM mail_asset_op o WHERE o.mail_id=m.mail_id AND o.status NOT IN (2,3,5)) LIMIT ?",
                r -> new long[] {u64(r, 1), u64(r, 2)}, owned.argsThen(cutoff, limit)));
        long invalid = sql.read(d, s -> s.count("SELECT COUNT(*) FROM (SELECT m.mail_id FROM mail_message m WHERE " + owned.sql()
                + " AND m.expire_ms=0 LIMIT ?) invalid_rows", owned.argsThen(limit)));
        int mails = 0, states = 0;
        for (long[] row : expired) {
            int left = limit - mails - states;
            if (left <= 0 || d.expired() || Thread.currentThread().isInterrupted())
                break;
            try {
                int[] removed = sql.tx(d, s -> deleteExpired(s, row[0], row[1], cutoff, left));
                mails += removed[0];
                states += removed[1];
            } catch (SQLException failure) { // 一封删不掉不挡后面的，下一轮再来
                LOG.warn("expired mail cleanup failed, mailId={} sqlState={} errorCode={}", Long.toUnsignedString(row[0]),
                        failure.getSQLState(), failure.getErrorCode());
            }
        }
        return new Swept(mails, states, invalid);
    }

    /** 回删掉的 {邮件, 领取记录} 行数。个人邮件（{@code owner} 非 0）只碰收件人那一个分区，广播的领取记录散在全部分区。 */
    private static int[] deleteExpired(AuthorityJdbc.Session s, long mail, long owner, long cutoff, int left) throws SQLException {
        boolean settled = owner == 0
                ? s.one("SELECT m.mail_id FROM mail_message m WHERE m.mail_id=? AND " + CLEANABLE
                                + " AND NOT EXISTS (SELECT 1 FROM mail_state t WHERE t.mail_id=m.mail_id AND t.claim_state NOT IN (0,1,3))"
                                + " AND NOT EXISTS (SELECT 1 FROM mail_asset_op o WHERE o.mail_id=m.mail_id AND o.status NOT IN (2,3,5))"
                                + " FOR UPDATE",
                        r -> u64(r, 1), U(mail), cutoff) != null
                : s.one("SELECT m.mail_id FROM mail_message m WHERE m.mail_id=? AND " + CLEANABLE
                                + " AND NOT EXISTS (SELECT 1 FROM mail_state t WHERE t.player_id=? AND t.mail_id=m.mail_id"
                                + " AND t.claim_state NOT IN (0,1,3)) AND NOT EXISTS (SELECT 1 FROM mail_asset_op o WHERE o.player_id=?"
                                + " AND o.mail_id=m.mail_id AND o.status NOT IN (2,3,5)) FOR UPDATE",
                        r -> u64(r, 1), U(mail), cutoff, U(owner), U(owner)) != null;
        if (!settled)
            return new int[] {0, 0};
        int states = owner == 0
                ? s.update("DELETE FROM mail_state WHERE mail_id=? AND claim_state IN (0,1,3) LIMIT ?", U(mail), left)
                : s.update("DELETE FROM mail_state WHERE player_id=? AND mail_id=? AND claim_state IN (0,1,3) LIMIT ?", U(owner), U(mail), left);
        // 名额用满说明领取记录可能还有剩，邮件行留到下一批；没用满就是删干净了，过期这么久不会再有新的。
        return new int[] {states == left ? 0 : s.update("DELETE FROM mail_message WHERE mail_id=?", U(mail)), states};
    }

    /** 清一批终结满保留期的资产指令，回删掉的行数；未决与待人工的永不删。终结时刻写在 {@code next_attempt_ms}，与到期扫描共用索引。 */
    public int cleanupTerminalOps(Deadline d, long now, int limit, WorkShard.SqlFilter owned) throws SQLException {
        if (owned.isNone())
            return 0;
        long cutoff = now - TERMINAL_OP_RETENTION_MS;
        var keys = sql.read(d, s -> s.list("SELECT op_id,player_id FROM " + owned.from("mail_asset_op", MailTables.PARTITION_COLUMN, partitioned)
                        + " WHERE " + owned.sql() + " AND status IN (2,3,5) AND next_attempt_ms<? LIMIT ?",
                MailStore::opKey, owned.argsThen(cutoff, limit)));
        int deleted = 0;
        for (var key : keys) {
            if (d.expired() || Thread.currentThread().isInterrupted())
                break;
            try {
                deleted += sql.tx(d, s -> s.update(
                        "DELETE FROM mail_asset_op WHERE op_id=? AND player_id=? AND status IN (2,3,5) AND next_attempt_ms<?",
                        U(key.id), U(key.player), cutoff));
            } catch (SQLException failure) { // 一条删不掉不挡后面的，下一轮再来
                LOG.warn("terminal mail asset op cleanup failed, opId={} sqlState={} errorCode={}", Long.toUnsignedString(key.id),
                        failure.getSQLState(), failure.getErrorCode());
            }
        }
        return deleted;
    }

    /**
     * 注销删角后的收尾清理，一次一批一个事务：先核角色行确实没了，再锁邮箱行，删他的个人邮件、领取记录、资产序号、已封存名单里的他，邮箱行最后删。
     * 还在导入的名单不碰，少一个人整份名单就封不上；终态资产指令是审计，由 {@link #cleanupTerminalOps} 按保留期清。
     *
     * @return 没有剩；false = 这一批已提交、还有剩
     */
    public boolean purgeRemovedRole(Deadline d, long player) throws SQLException {
        require(player != 0, INVALID);
        return sql.tx(d, s -> {
            if (s.one("SELECT player_id FROM player WHERE player_id=? FOR UPDATE", r -> u64(r, 1), U(player)) != null)
                throw new IllegalStateException("refusing to purge mail of a role that still exists, player=" + Long.toUnsignedString(player));
            s.one("SELECT player_id FROM mail_box WHERE player_id=? FOR UPDATE", r -> u64(r, 1), U(player));
            if (s.update("DELETE FROM mail_message WHERE owner_player_id=? LIMIT ?", U(player), PURGE_ROWS) == PURGE_ROWS
                    || s.update("DELETE FROM mail_state WHERE player_id=? LIMIT ?", U(player), PURGE_ROWS) == PURGE_ROWS)
                return false;
            s.update("DELETE FROM mail_player_op_seq WHERE player_id=?", U(player));
            var sealed = s.list("SELECT q.sender_kind,q.campaign_id,q.manifest_generation FROM mail_campaign_recipient q JOIN mail_campaign c "
                            + "ON c.sender_kind=q.sender_kind AND c.campaign_id=q.campaign_id AND c.manifest_generation=q.manifest_generation "
                            + "WHERE q.player_id=? AND c.state=2 LIMIT ?",
                    r -> new long[] {r.getInt(1), u64(r, 2), u64(r, 3)}, U(player), PURGE_STATEMENTS);
            for (long[] campaign : sealed)
                s.update("DELETE FROM mail_campaign_recipient WHERE sender_kind=? AND campaign_id=? AND manifest_generation=? AND player_id=?",
                        campaign[0], U(campaign[1]), U(campaign[2]), U(player));
            if (sealed.size() == PURGE_STATEMENTS)
                return false;
            s.update("DELETE FROM mail_box WHERE player_id=?", U(player));
            return true;
        });
    }

    public Operation lease(Deadline d, OpKey key, long now, long token) throws SQLException {
        return sql.tx(d, s -> {
            if (s.update("UPDATE mail_asset_op SET lease_until_ms=?,lease_token=?,last_send_ms=? WHERE op_id=? AND player_id=? AND status=1 "
                         + "AND lease_until_ms<?",
                        now + 10000, U(token), now, U(key.id), U(key.player), now)
                    != 1)
                return null;
            return s.one("SELECT op_id,player_id,mail_id,claim_version,seq,stream_epoch,payload,lease_token FROM mail_asset_op "
                         + "WHERE op_id=? AND player_id=?",
                    r -> new Operation(u64(r, 1), u64(r, 2), u64(r, 3), u64(r, 4), u64(r, 5), u64(r, 6), r.getBytes(7), u64(r, 8)),
                    U(key.id), U(key.player));
        });
    }
    /**
     * 仓储再次按独立SQL账本分类；缺证据/窗外/旧纪元一律重排，不能凭在线durable终结。
     *
     * @param answer scene 这次的答复，只在重排时记到行上；null（没有答复）记成 RETRY。last_outcome 停在 0 只能是要人看的行，
     *               {@link PendingClass#ALERT} 靠它挑
     */
    public void settle(Deadline d, Operation op, PersistedAssetLedger ledger, AssetOpResponse answer) throws SQLException {
        var proof = ledger == null || !ledger.identityMatches(5, op.epoch, op.seq, op.id,
                com.game.api.asset.AssetOpSignatures.requestDigest(op.request()))
                ? null : ledger.outcomeOf(5, op.epoch, op.seq);
        int outcome = proof == null || !proof.conclusive() ? 0 : proof.partial() ? 4 : proof.state() == AssetSeqState.APPLIED ? 1 : 2;
        int reason = proof == null ? 0 : proof.rejectionReason();
        long now = clock.getAsLong();
        sql.tx(d, s -> {
            lock(s, op.player);
            var state = s.one("SELECT current_op_id,claim_version,claim_state FROM mail_state WHERE player_id=? AND mail_id=? FOR UPDATE",
                    r -> new long[] {u64(r, 1), u64(r, 2), r.getLong(3)}, U(op.player), U(op.mail));
            var lease = s.one("SELECT status,lease_token,attempts FROM mail_asset_op WHERE op_id=? AND player_id=? FOR UPDATE",
                    r -> new long[] {r.getLong(1), u64(r, 2), r.getLong(3)}, U(op.id), U(op.player));
            if (lease == null || lease[0] != 1 || lease[1] != op.token)
                return null;
            if (outcome == 0) {
                long delayMs = Math.min(60_000L, 2_000L << Math.min(5, (int) Math.max(0L, lease[2])));
                s.update("UPDATE mail_asset_op SET attempts=attempts+1,next_attempt_ms=?,lease_until_ms=0,last_outcome=?,last_reason=?,"
                         + "updated_ms=? WHERE op_id=? AND player_id=?",
                        now + delayMs, answer == null ? AssetOutcome.ASSET_OUTCOME_RETRY_VALUE : answer.getOutcomeValue(),
                        answer == null ? 0 : answer.getReason(), now, U(op.id), U(op.player));
                return null;
            }
            require(state != null && state[0] == op.id && state[1] == op.version && state[2] == 2, CONFLICT);
            int claim = outcome == 1 ? 3 : outcome == 4 ? 4 : 1, status = outcome == 1 ? 2 : outcome == 4 ? 4 : 3;
            int reasonTip = outcome == 4 ? MANUAL : reason;
            require(s.update("UPDATE mail_state SET claim_state=?,reason_tip_id=?,updated_ms=? WHERE player_id=? AND mail_id=? AND "
                             + "current_op_id=? AND claim_version=? AND claim_state=2",
                            claim, reasonTip, now, U(op.player), U(op.mail), U(op.id), U(op.version))
                            == 1,
                    CONFLICT);
            // next_attempt_ms 从此记终结时刻，终态清理按它判保留期。
            s.update("UPDATE mail_asset_op SET status=?,durable=1,last_outcome=?,last_reason=?,reason_tip_id=?,next_attempt_ms=?,"
                     + "lease_until_ms=0,updated_ms=? WHERE op_id=? AND player_id=?",
                    status, outcome == 4 ? 1 : outcome, reason, reasonTip, now, now, U(op.id), U(op.player));
            return null;
        });
    }
}
