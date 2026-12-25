package com.game.guild.store;

import com.game.api.proto.AssetStream;
import com.game.common.deadline.Deadline;
import com.game.guild.rules.GuildLimits;
import com.game.guild.store.JdbcEconomyStore.SeqAlloc;
import com.game.guild.store.pb.GuildAssetOpKind;
import com.game.guild.store.pb.GuildAssetOpRow;
import com.game.guild.store.pb.GuildAssetOpStatus;
import com.game.guild.war.GuildWarStore.CreditFenceState;
import com.game.guild.war.GuildWarStore.RoleFence;
import com.game.proto.TransactionType;
import com.google.protobuf.ByteString;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 帮徽买断的待退款行 guild_emblem_refund_owed（基线 emblem_refund_owed.go、guild_emblem_refund.go）。
 *
 * <p>帮主用个人真实灵石买断帮徽，扣款到账时帮会已解散（或徽记编号无效）：灵石已扣，徽记无处可置。终结事务同一次提交插一行（{@link #insertTx}），
 * 进程在提交之后崩溃也丢不了；{@link #convertDue} 把它转成一条 GUILD_CREDIT 退款指令，由重投循环把原扣款包退回下单人。
 * 不在终结事务里直接插退款指令：那要先锁 seq 行，它在全序里排在终结已经持有的指令行之前；指令号也要在事务外申请。
 *
 * <p><b>一笔买断至多退一次</b>：幂等键是本行主键（买断指令号），不是退款指令号。删本行的人（转换、删角清理）都先锁他的护栏副本，所以持着它读到本行还在、
 * 插完指令同一事务删掉本行，别的副本再来就读不到了。每个副本都跑、不选主。线程安全。
 */
public final class EmblemRefundOwedStore {

    private static final Logger log = LoggerFactory.getLogger(EmblemRefundOwedStore.class);

    /** 一页 / 一轮看多少行（owedPageSize、owedMaxRowsPerRound）；看不完的下一轮从游标接着看。 */
    static final int PAGE_SIZE = 50;
    static final int MAX_ROWS_PER_ROUND = 500;

    private static final int STREAM_GUILD_CREDIT = AssetStream.ASSET_STREAM_GUILD_CREDIT_VALUE;

    static final String INSERT = "INSERT INTO guild_emblem_refund_owed (player_id, purchase_op_id, guild_id, emblem_id, payload, created_ms)"
            + " VALUES (?, ?, ?, ?, ?, ?)";
    /** 键集翻页（普通读，走 created_ms 索引）：队头若是长期收不了的人，后面的人不能被饿死。 */
    static final String SELECT_PAGE = "SELECT player_id, purchase_op_id, guild_id, emblem_id, payload, created_ms FROM guild_emblem_refund_owed"
            + " WHERE created_ms > ? OR (created_ms = ? AND (player_id > ? OR (player_id = ? AND purchase_op_id > ?)))"
            + " ORDER BY created_ms, player_id, purchase_op_id LIMIT ?";
    static final String EXISTS = "SELECT 1 FROM guild_emblem_refund_owed WHERE player_id = ? AND purchase_op_id = ?";
    static final String DELETE = "DELETE FROM guild_emblem_refund_owed WHERE player_id = ? AND purchase_op_id = ?";

    /** 欠下单人的一笔：{@code payload} 是买断指令的扣款包原字节，按它原额退回。 */
    record Owed(long playerId, long purchaseOpId, long guildId, int emblemId, byte[] payload, long createdMs) {
    }

    private record Cursor(long createdMs, long playerId, long purchaseOpId) {
        private static final Cursor HEAD = new Cursor(0L, 0L, 0L);
    }

    /** 一行的去向；后四种都没插指令。 */
    enum Conversion {
        CONVERTED,
        /** 他本流的未决指令仍满。 */
        STILL_FULL,
        /** 角色寄售中，不能收东西。 */
        FROZEN,
        /** 角色已删除，本行删掉、这一笔放弃。挂起判定挡着有欠款的角色删角，正常走不到。 */
        ABANDONED,
        /** 别的副本刚转走。 */
        GONE
    }

    private final BackgroundTx tx;
    private final RoleFence roleFence;
    /** 上一轮看到哪一行；持本对象锁。 */
    private Cursor cursor = Cursor.HEAD;

    public EmblemRefundOwedStore(BackgroundTx tx, RoleFence roleFence) {
        this.tx = Objects.requireNonNull(tx, "tx");
        this.roleFence = Objects.requireNonNull(roleFence, "roleFence");
    }

    /**
     * 买断的终结事务里记一笔欠款（锁序最后）。扣款包为空就抛：空包转成的退款指令 scene 会判坏包，这笔灵石再也退不回来，
     * 宁可让终结整笔回滚、行留在 PENDING 重投并报错。
     */
    public static void insertTx(GuildJdbc t, long playerId, long purchaseOpId, long guildId, int emblemId, byte[] payload, long nowMs)
            throws SQLException {
        if (playerId == 0 || purchaseOpId == 0 || nowMs == 0 || payload == null || payload.length == 0) {
            throw new IllegalStateException("owed emblem refund needs a player, a purchase op, a payload and a time: player=" + id(playerId)
                    + " purchase_op=" + id(purchaseOpId) + " payload_bytes=" + (payload == null ? 0 : payload.length) + " now=" + nowMs);
        }
        t.updateExactlyOne("insert owed emblem refund (player=" + id(playerId) + " purchase_op=" + id(purchaseOpId) + ")", INSERT,
                playerId, purchaseOpId, guildId, emblemId, payload, nowMs);
    }

    /**
     * 转换一轮：从上次停下的地方翻页，看到表尾就回到表头。一行出错只跳过这一行；本轮已判仍满 / 仍冻结的人，他名下其余行不再试。
     * 发不出退款指令号时整轮停下（后面的行一样发不出来），行都留着。
     *
     * @return 本轮转成退款指令的行数（重投循环会领走它们）
     */
    public synchronized int convertDue(LongSupplier refundOpIds, LongSupplier clockMs, Deadline deadline) {
        Set<Long> waiting = new HashSet<>();
        int scanned = 0;
        int converted = 0;
        int failed = 0;
        while (scanned < MAX_ROWS_PER_ROUND && !deadline.expired()) {
            List<Owed> page = page(cursor, deadline);
            for (Owed owed : page) {
                if (deadline.expired()) {
                    return converted;
                }
                scanned++;
                if (!waiting.contains(owed.playerId())) {
                    long refundOpId = refundOpIds.getAsLong();
                    if (refundOpId == 0) {
                        throw new IllegalStateException("op id generator returned 0, owed emblem refunds stay queued");
                    }
                    switch (convertQuietly(owed, refundOpId, clockMs.getAsLong())) {
                        case CONVERTED -> converted++;
                        case STILL_FULL, FROZEN -> waiting.add(owed.playerId());
                        case ABANDONED, GONE -> { }
                        case null -> failed++;
                    }
                }
                cursor = new Cursor(owed.createdMs(), owed.playerId(), owed.purchaseOpId());
            }
            if (page.size() < PAGE_SIZE) {
                cursor = Cursor.HEAD;
                break;
            }
        }
        if (converted > 0 || failed > 0) {
            log.info("[GuildAsset] owed emblem refunds: scanned={} converted={} waiting_players={} failed={}", scanned, converted,
                    waiting.size(), failed);
        }
        return converted;
    }

    /** null = 出错，行还在，以后的轮次再试。 */
    private Conversion convertQuietly(Owed owed, long refundOpId, long nowMs) {
        try {
            Conversion result = convert(owed, refundOpId, nowMs);
            if (result == Conversion.CONVERTED) {
                log.info("[GuildAsset] owed emblem refund converted purchase_op_id={} refund_op_id={} player_id={} guild_id={} emblem_id={}",
                        id(owed.purchaseOpId()), id(refundOpId), id(owed.playerId()), id(owed.guildId()), owed.emblemId());
            } else if (result == Conversion.ABANDONED) {
                log.error("[GuildAsset] owed emblem refund of purchase op {} abandoned: player {} has been removed", id(owed.purchaseOpId()),
                        id(owed.playerId()));
            }
            return result;
        } catch (RuntimeException e) {
            log.error("[GuildAsset] convert owed emblem refund of purchase op {} (player {}) failed, retried later",
                    id(owed.purchaseOpId()), id(owed.playerId()), e);
            return null;
        }
    }

    /** 一行一个事务：护栏副本 → 本行还在不在 → seq 行 → 插退款指令 → 删本行。 */
    Conversion convert(Owed owed, long refundOpId, long nowMs) {
        return tx.run(BackgroundTx.Op.EMBLEM_REFUND, Deadline.after(GuildLimits.ASSET_STORE_FINALIZE_BUDGET_MS),
                GuildLimits.BACKGROUND_TX_ATTEMPTS, t -> {
                    CreditFenceState fence = roleFence.classifyInTx(t.connection(), owed.playerId());
                    if (fence == CreditFenceState.FROZEN) {
                        return Conversion.FROZEN;
                    }
                    if (!t.exists(EXISTS, owed.playerId(), owed.purchaseOpId())) {
                        return Conversion.GONE;
                    }
                    if (fence == CreditFenceState.DELETED) {
                        return t.update(DELETE, owed.playerId(), owed.purchaseOpId()) == 1 ? Conversion.ABANDONED : Conversion.GONE;
                    }
                    JdbcEconomyStore.ensureSeqRowTx(t, owed.playerId(), STREAM_GUILD_CREDIT, nowMs);
                    SeqAlloc alloc = JdbcEconomyStore.allocateSeq(t, owed.playerId(), STREAM_GUILD_CREDIT, nowMs);
                    if (alloc == null) {
                        return Conversion.STILL_FULL;
                    }
                    t.update(AssetOpColumns.INSERT, AssetOpColumns.insertArgs(refundRow(owed, refundOpId, alloc, nowMs)));
                    t.updateExactlyOne("delete owed emblem refund (player=" + id(owed.playerId()) + " purchase_op=" + id(owed.purchaseOpId())
                            + ")", DELETE, owed.playerId(), owed.purchaseOpId());
                    return Conversion.CONVERTED;
                });
    }

    /** 不设截止：退的是玩家自己的钱，离线、背包满都只是等。不带租约：重投循环下一轮就领得到。 */
    private static GuildAssetOpRow refundRow(Owed owed, long refundOpId, SeqAlloc alloc, long nowMs) {
        return GuildAssetOpRow.newBuilder()
                .setOpId(refundOpId)
                .setPlayerId(owed.playerId())
                .setStream(STREAM_GUILD_CREDIT)
                .setSeq(alloc.seq())
                .setGuildId(owed.guildId())
                .setKind(GuildAssetOpKind.GUILD_ASSET_OP_KIND_EMBLEM_REFUND)
                .setStatus(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING)
                .setNextAttemptMs(nowMs)
                .setPayload(ByteString.copyFrom(owed.payload()))
                .setRefId(owed.emblemId())
                .setRefCount(1)
                .setCreatedMs(nowMs)
                .setUpdatedMs(nowMs)
                .setTxType(TransactionType.TX_GUILD_EMBLEM_REFUND_VALUE)
                .setStreamEpoch(alloc.epoch())
                .build();
    }

    private List<Owed> page(Cursor after, Deadline deadline) {
        return tx.autocommit(deadline.earlierOf(Deadline.after(GuildLimits.ASSET_STORE_READ_BUDGET_MS)),
                db -> db.list(SELECT_PAGE, rs -> new Owed(GuildJdbc.u64(rs, 1), GuildJdbc.u64(rs, 2), GuildJdbc.u64(rs, 3),
                                GuildJdbc.u32(rs, 4), rs.getBytes(5), GuildJdbc.u64(rs, 6)),
                        after.createdMs(), after.createdMs(), after.playerId(), after.playerId(), after.purchaseOpId(), PAGE_SIZE));
    }

    private static String id(long unsigned) {
        return Long.toUnsignedString(unsigned);
    }
}
