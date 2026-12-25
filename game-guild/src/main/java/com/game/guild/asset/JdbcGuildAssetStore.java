package com.game.guild.asset;

import com.game.api.proto.AssetOutcome;
import com.game.common.deadline.Deadline;
import com.game.common.deadline.Deadline.DependencyException;
import com.game.common.time.GameDay;
import com.game.common.workshard.WorkShard;
import com.game.common.zone.MergedZoneResolver;
import com.game.guild.asset.AssetOpDecisions.CounterRefund;
import com.game.guild.asset.AssetOpMetrics.PendingClass;
import com.game.guild.rules.GuildLimits;
import com.game.guild.rules.GuildTips;
import com.game.guild.store.AssetOpColumns;
import com.game.guild.store.BackgroundTx;
import com.game.guild.store.EmblemRefundOwedStore;
import com.game.guild.store.GuildJdbc;
import com.game.guild.store.GuildStoreException;
import com.game.guild.store.GuildTables;
import com.game.guild.store.GuildTxOp;
import com.game.guild.store.Invalidation;
import com.game.guild.store.JdbcEconomyStore;
import com.game.guild.store.JdbcGuildStore;
import com.game.guild.store.pb.GuildAssetOpKind;
import com.game.guild.store.pb.GuildAssetOpRow;
import com.game.guild.store.pb.GuildAssetOpStatus;
import com.game.proto.guild.GuildWarBountyStatus;
import com.google.protobuf.InvalidProtocolBufferException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link GuildAssetStore} 的 MySQL 实现（语句逐字对齐 mmorpg asset_store.go 与 asset_op_divergence_repo.go；编号见 guild-economy-spec §1.4
 * 的 SQL 目录）。契约与纪律见接口注释；这里补锁序推演。
 *
 * <p><b>锁序</b>（asset_store.go:21-75）：与预留事务同向 G → M → Q → O → C。终结的取锁顺序：DONATE + APPLIED 为 G → M → O；
 * SHOP + 拒绝为 M → Q → O → C；DONATE + 拒绝为 Q → O → C（{@link #lockCounterparty}）。计数行上的全部悲观写者先在同一 (p, stream) 的
 * Q 行上串行（C6）：预留的带上限 upsert 在 AllocateSeq 里已持 Q，退次数 / 退限购在这里最后锁 Q；清理不持 Q，靠「截止至少早 8 天」与
 * upsert 不相遇（C5 补遗），与退款同为主键点锁同序。终结对 op 行的主键 CAS 不需要 Q 守卫：AllocateSeq 的未决行是普通读，预留对 op 表
 * 除自己插入的新行外不持任何锁——这条依赖预留事务是 READ COMMITTED。帮徽买断没处置时插的待退款行排在全序最后。
 *
 * <p><b>TiDB 附加规则</b>（asset_store.go:35-62，V1 / C5 / G-C2）：凡改到二级索引列或删行的写，一律进显式 RC 事务且先用完整主键点锁
 * （{@link JdbcEconomyStore#LOCK_ASSET_OP}，(op_id, player_id) 两列都写）；领取保留自动提交（只改无索引列，单 key、不会只拿到一部分），不许包进事务。MySQL 下点锁与
 * 随后的主键写锁同一条聚簇记录，锁集不变。Java 首批只上 MySQL，照抄（同 guild-spec §1.5(e)）。
 *
 * <p>与基线的差异：E9（终结回调带显式 {@link DeliveryOrigin}）；提交后失效经 {@link GuildAssetStore.Listener}（4.4 的失效组件由装配绑定）。线程安全；全部方法阻塞。
 */
public final class JdbcGuildAssetStore implements GuildAssetStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcGuildAssetStore.class);

    private static final int PENDING = GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING_VALUE;
    private static final int APPLIED = GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_APPLIED_VALUE;
    private static final int REJECTED = GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_REJECTED_VALUE;
    private static final int ABORTED = GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_ABORTED_VALUE;
    private static final int APPLIED_PARTIAL = GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_APPLIED_PARTIAL_VALUE;
    private static final int ABANDONED = GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_ABANDONED_VALUE;
    private static final int OUTCOME_UNKNOWN = AssetOutcome.ASSET_OUTCOME_UNKNOWN_VALUE;

    // guild_asset_op、guild_client_request、guild_daily_counter 三张表按 player_id 分区（GuildTables）：语句要么带 player_id 等值 / IN，
    // 要么是下面的 ShardedRead（只列自己负责的分区），要么写明「有意读全部分区」并登记在 GuildPartitionedStatementsTest。

    /**
     * 按片分工的后台候选读。片号 = player_id % 64 = 分区号，所以「归本副本的片」写两遍：来源只列自己的分区（TiDB 从等值与 IN 推分区，
     * 不从 MOD 推，不列就把 64 个分区各读一遍），条件照写（MySQL 不分区，归属只靠它）。实参：片号在前，其余在后。
     */
    record ShardedRead(String columns, String table, String rest) {
        String sql(WorkShard.SqlFilter owned, boolean partitioned) {
            return "SELECT " + columns + " FROM " + owned.from(table, GuildTables.PARTITION_COLUMN, partitioned)
                    + " WHERE " + owned.sql() + " AND " + rest;
        }
    }

    // ---------------------------------------------------------------- O：领取 / 重排 / 终结
    /** O9：ListDue 第一段（新行，attempts &lt; 3）。非加锁读，只回主键。 */
    static final ShardedRead LIST_DUE_FRESH = new ShardedRead("`op_id`, `player_id`", GuildTables.ASSET_OP,
            "`status` = ? AND `next_attempt_ms` <= ? AND `lease_until_ms` < ? AND `attempts` < ?"
                    + " ORDER BY `next_attempt_ms` ASC, `op_id` ASC LIMIT ?");
    /** O10：ListDue 第二段（老行，只补缺口）。 */
    static final ShardedRead LIST_DUE_AGED = new ShardedRead("`op_id`, `player_id`", GuildTables.ASSET_OP,
            "`status` = ? AND `next_attempt_ms` <= ? AND `lease_until_ms` < ? AND `attempts` >= ?"
                    + " ORDER BY `next_attempt_ms` ASC, `op_id` ASC LIMIT ?");
    /** O11：领取的主键 CAS（<b>自动提交</b>）；首项先将旧租约折入 last_send_ms（LastSendMs 契约第 2、5 条）。 */
    static final String CLAIM = "UPDATE guild_asset_op"
            + " SET `last_send_ms` = GREATEST(IF(`last_send_ms` = 0, GREATEST(`created_ms`, `updated_ms`), `last_send_ms`), `lease_until_ms`),"
            + " `lease_until_ms` = ?, `lease_token` = ?, `updated_ms` = ?"
            + " WHERE `op_id` = ? AND `player_id` = ? AND `status` = ? AND `lease_until_ms` < ?";
    /**
     * O12'：只知道 op_id 时查它属于哪个玩家（{@link #keyOf}）。<b>有意读全部分区</b>：只给人工终结与 assetopfix 读行用。LIMIT 2 是为了看得见
     * 「同一个 op_id 出现在两个玩家名下」：主键带上玩家号之后库不再替 op_id 判重，全局唯一靠发号。
     */
    static final String SELECT_OWNER = "SELECT `player_id` FROM guild_asset_op WHERE `op_id` = ? LIMIT 2";
    /**
     * O13：毒行推迟。令牌之外还要带 {@code status = PENDING}：人工终结的 CAS 只看 status、不换令牌，它可能恰好落在领取的 CAS 与这里之间；
     * 只凭令牌会把已终结的行改回「一小时后再来」、抹掉 last_outcome（asset_store.go:198-203）。
     */
    static final String POISON = "UPDATE guild_asset_op"
            + " SET `last_outcome` = ?, `next_attempt_ms` = ?, `lease_until_ms` = 0, `updated_ms` = ?"
            + " WHERE `op_id` = ? AND `player_id` = ? AND `lease_token` = ? AND `status` = ?";
    /** O14：重排（可能已发出的推进 last_send_ms，本地 NOT_HERE 不推进）。0 行 → 租约已丢。 */
    static final String RESCHEDULE = "UPDATE guild_asset_op"
            + " SET `attempts` = `attempts` + 1, `next_attempt_ms` = ?, `lease_until_ms` = 0,"
            + " `durable` = ?, `last_outcome` = ?, `last_reason` = ?, `updated_ms` = ?,"
            + " `last_send_ms` = IF(?, GREATEST(`last_send_ms`, ?), `last_send_ms`)"
            + " WHERE `op_id` = ? AND `player_id` = ? AND `status` = ? AND `lease_token` = ?";
    /** O15：终结前在事务外读的<b>不可变列</b>（插入之后没有任何路径改它们）。stream 给 Q 守卫用，不按 kind 反推。 */
    static final String SELECT_IMMUTABLE = "SELECT `player_id`, `guild_id`, `stream`, `kind`, `ref_id`, `ref_count`, `period_key`,"
            + " `contribution_delta`, `funds_delta`, `payload` FROM guild_asset_op WHERE `op_id` = ? AND `player_id` = ?";
    /** O16：终结的 CAS（{@code status = PENDING} 是「一次且仅一次」的最后一道闸）。同写 next_attempt_ms = now。 */
    static final String FINALIZE = "UPDATE guild_asset_op"
            + " SET `status` = ?, `durable` = 1, `last_outcome` = ?, `last_reason` = ?, `reason_tip_id` = ?,"
            + " `lease_until_ms` = 0, `next_attempt_ms` = ?, `updated_ms` = ?"
            + " WHERE `op_id` = ? AND `player_id` = ? AND `status` = ?";
    /** O17：人工终结的 CAS（不置 durable、不改 last_outcome；同写 next_attempt_ms = now）。末尾三列是读证据时的见证。 */
    static final String RESOLVE = "UPDATE guild_asset_op"
            + " SET `status` = ?, `resolved_by` = ?, `resolve_reason` = ?, `lease_until_ms` = 0,"
            + " `next_attempt_ms` = ?, `updated_ms` = ?"
            + " WHERE `op_id` = ? AND `player_id` = ? AND `status` = ?"
            + " AND `lease_until_ms` = ? AND `last_send_ms` = ? AND `attempts` = ?";
    /** O17''：放弃的 CAS。带令牌：判定期间被别的副本接管（它可能已经发出请求）就落空。不置 durable、不改 last_outcome / last_reason。 */
    static final String ABANDON = "UPDATE guild_asset_op"
            + " SET `status` = ?, `lease_until_ms` = 0, `next_attempt_ms` = ?, `updated_ms` = ?"
            + " WHERE `op_id` = ? AND `player_id` = ? AND `status` = ? AND `lease_token` = ?";
    /** 判定「这一轮不放弃」之后归还租约（自动提交，理由同 {@link #CLAIM}）。 */
    static final String RELEASE_LEASE = "UPDATE guild_asset_op SET `lease_until_ms` = 0, `updated_ms` = ?"
            + " WHERE `op_id` = ? AND `player_id` = ? AND `status` = ? AND `lease_token` = ?";
    /** 放弃候选：只列本副本负责的片，按 op_id 翻页。 */
    static final ShardedRead LIST_ABANDON_CANDIDATES = new ShardedRead("`op_id`, `player_id`", GuildTables.ASSET_OP,
            "`status` = ? AND `created_ms` < ? AND `op_id` > ? ORDER BY `op_id` ASC LIMIT ?");
    /** 一名玩家的未决行（落地唤醒）。 */
    static final String LIST_PENDING_BY_PLAYER = "SELECT `op_id`, `player_id` FROM guild_asset_op"
            + " WHERE `player_id` = ? AND `status` = ? ORDER BY `created_ms` ASC, `op_id` ASC LIMIT ?";
    /** 帮徽买断扣到账却没处置：把原因写进指令行（恰好一行），回包与重放据此说真话。 */
    static final String SET_NOT_PLACED_REASON = "UPDATE guild_asset_op SET `reason_tip_id` = ? WHERE `op_id` = ? AND `player_id` = ?";
    /**
     * O18：未决行按流与 {@link PendingClass}（取它的次序号）归类，先判到哪类算哪类。scene 自己回 NOT_HERE 一律带原因码，本地合成的不带、或带粘着的
     * 27007，靠这个分开「在加载、在换图」与「不在线」。只看最该先重投的 {@link GuildLimits#ASSET_PENDING_AGE_SCAN_ROWS} 行：离线玩家的未决行会
     * 停放很久、越攒越多，而指标每 30 秒问一次；该重投却没人投的行一定排在最前。<b>有意读全部分区</b>：全表口径的指标，不按玩家分工。
     */
    static final String PENDING_BY_CLASS = "SELECT `stream`, `pending_class`, COUNT(*), MIN(`created_ms`) FROM (SELECT `stream`, `created_ms`,"
            + " CASE WHEN `attempts` > 0 AND `last_outcome` = " + AssetOutcome.ASSET_OUTCOME_UNKNOWN_VALUE
            + " THEN " + PendingClass.ALERT.ordinal()
            + " WHEN `last_outcome` = " + AssetOutcome.ASSET_OUTCOME_NOT_HERE_VALUE + " AND `last_reason` <> "
            + AssetOpDecisions.REASON_PLAYER_NOT_HERE + " THEN " + PendingClass.OFFLINE.ordinal()
            + " ELSE " + PendingClass.ONLINE_RETRY.ordinal() + " END AS `pending_class` FROM guild_asset_op"
            + " WHERE `status` = ? ORDER BY `next_attempt_ms` ASC, `op_id` ASC LIMIT ?) AS head GROUP BY `stream`, `pending_class`";
    /** O19：assetopfix list。<b>有意读全部分区</b>：运维列卡住的未决行，不按玩家分工。 */
    static final String LIST_STUCK = "SELECT " + AssetOpColumns.COLUMNS + " FROM guild_asset_op"
            + " WHERE `status` = ? AND `created_ms` < ? ORDER BY `created_ms` ASC, `op_id` ASC LIMIT ?";

    // ---------------------------------------------------------------- 对侧账（G / M / Q / C）
    /** G14：终结 DONATE APPLIED 锁帮会行。读不到 = 已解散（orphan）。 */
    static final String LOCK_GUILD_FUNDS = "SELECT funds FROM guild WHERE guild_id = ? FOR UPDATE";
    /** G15：记资金（恰好一行）。 */
    static final String CREDIT_GUILD_FUNDS = "UPDATE guild SET funds = funds + ? WHERE guild_id = ?";
    /** G18：B3 定制帮徽扣款终结：置解锁位（第 emblem_id − 1 位）并换上它（绝不动帮会资金）。 */
    static final String UNLOCK_GUILD_EMBLEM = "UPDATE guild SET unlocked_emblem_bits = unlocked_emblem_bits | ?,"
            + " emblem_skin_id = ? WHERE guild_id = ?";
    /** M15：记帮贡（累计与可用同加；恰好一行）。 */
    static final String CREDIT_CONTRIBUTION = "UPDATE guild_member FORCE INDEX (PRIMARY)"
            + " SET contribution_total = contribution_total + ?, contribution_balance = contribution_balance + ?"
            + " WHERE guild_id = ? AND player_id = ?";
    /** M16：兑换退帮贡（恰好一行）。 */
    static final String REFUND_CONTRIBUTION = "UPDATE guild_member FORCE INDEX (PRIMARY)"
            + " SET contribution_balance = contribution_balance + ? WHERE guild_id = ? AND player_id = ?";
    /** Q5：退次数 / 退限购分支的计数行守卫（C6；缺行不算错，只管锁序）。只许完整主键等值 + FOR UPDATE。 */
    static final String LOCK_SEQ_GUARD = "SELECT `next_seq` FROM guild_player_op_seq WHERE `player_id` = ? AND `stream` = ? FOR UPDATE";
    /** C4：退次数 / 退限购（不自检：计数行可能已被清理；IF 兜到 0 防 unsigned 减穿报 1690）。 */
    static final String REFUND_COUNTER = "UPDATE guild_daily_counter SET used_count = IF(used_count >= ?, used_count - ?, 0),"
            + " updated_ms = ? WHERE player_id = ? AND counter_kind = ? AND ref_id = ? AND period_key = ?";

    // ---------------------------------------------------------------- 清理
    /**
     * O20：终态行候选（APPLIED / REJECTED / ABORTED / ABANDONED；不含 APPLIED_PARTIAL 与 PENDING）。按 op_id 升序只为稳定分批，判龄靠
     * next_attempt_ms。
     */
    static final ShardedRead LIST_CLEANUP_TERMINAL_OPS = new ShardedRead("`op_id`, `player_id`", GuildTables.ASSET_OP,
            "`status` IN (?, ?, ?, ?) AND `next_attempt_ms` < ? ORDER BY `op_id` ASC LIMIT ?");
    /** O21：终态行带复核点删（之前先 O2 点锁）。 */
    static final String CLEANUP_TERMINAL_OP = "DELETE FROM guild_asset_op"
            + " WHERE `op_id` = ? AND `player_id` = ? AND `status` IN (?, ?, ?, ?) AND `next_attempt_ms` < ?";
    /** C5：计数行候选（period_key 范围；日键与周键各走一段）。 */
    static final ShardedRead LIST_CLEANUP_COUNTERS = new ShardedRead("player_id, counter_kind, ref_id, period_key",
            GuildTables.DAILY_COUNTER, "period_key BETWEEN ? AND ? ORDER BY player_id, counter_kind, ref_id, period_key LIMIT ?");
    /** C6：计数行清理点锁（4 列完整主键等值 + FOR UPDATE，与退款的主键点改同序）。 */
    static final String LOCK_CLEANUP_COUNTER = "SELECT period_key FROM guild_daily_counter"
            + " WHERE player_id = ? AND counter_kind = ? AND ref_id = ? AND period_key = ? FOR UPDATE";
    /** C7：计数行带范围复核点删。 */
    static final String CLEANUP_COUNTER = "DELETE FROM guild_daily_counter"
            + " WHERE player_id = ? AND counter_kind = ? AND ref_id = ? AND period_key = ? AND period_key BETWEEN ? AND ?";
    /** R3：客户端幂等键去重记录的过期候选（created_ms 早于截止，走 idx_guild_client_request_0；按创建时刻升序）。 */
    static final ShardedRead LIST_CLEANUP_CLIENT_REQUESTS = new ShardedRead("`player_id`, `client_request_id`",
            GuildTables.CLIENT_REQUEST, "`created_ms` < ? ORDER BY `created_ms` ASC LIMIT ?");
    /**
     * R4：去重记录清理点锁（完整主键等值 + FOR UPDATE，Point_Get 快路径；复核条件留在点删里）。本表别的写者只有预留插新行（created_ms = 请求的 now，
     * 远在截止之后），行集合不相交；点锁只为让多个副本的清理排队。
     */
    static final String LOCK_CLEANUP_CLIENT_REQUEST = "SELECT `op_id` FROM guild_client_request"
            + " WHERE `player_id` = ? AND `client_request_id` = ? FOR UPDATE";
    /** R5：去重记录带 created_ms 复核点删。 */
    static final String CLEANUP_CLIENT_REQUEST = "DELETE FROM guild_client_request"
            + " WHERE `player_id` = ? AND `client_request_id` = ? AND `created_ms` < ?";

    // ---------------------------------------------------------------- O22：回档检查（拼接；只拼结构，值全走占位符）
    static final String APPLIED_OPS_SELECT = "SELECT o.`op_id`, o.`player_id`, o.`guild_id`, o.`stream`, o.`kind`, o.`status`,"
            + " o.`funds_delta`, o.`contribution_delta`, o.`updated_ms` FROM guild_asset_op o";
    /** 仅 zone_id ≠ 0：LEFT JOIN 而不是 INNER JOIN——解散会删 guild 行，INNER JOIN 会丢掉「入账后解散」的行。 */
    static final String APPLIED_OPS_ZONE_JOIN = " LEFT JOIN guild g ON g.guild_id = o.`guild_id`";
    /** 两个状态占位符依次绑 APPLIED、APPLIED_PARTIAL。 */
    static final String APPLIED_OPS_WHERE_HEAD = " WHERE o.`status` IN (?, ?) AND o.`next_attempt_ms` > ? AND o.`player_id` IN (";
    static final String APPLIED_OPS_WHERE_TAIL = ") AND o.`op_id` > ?";
    /** 仅 zone_id ≠ 0：帮会行记的是原始区、合服不改写，所以按一组原始区查；g.guild_id IS NULL = 帮会已解散，照样保留。 */
    static final String APPLIED_OPS_ZONE_FILTER_HEAD = " AND (g.zone_id IN (";
    static final String APPLIED_OPS_ZONE_FILTER_TAIL = ") OR g.guild_id IS NULL)";
    /** 多取一行（limit + 1）只用来判断还有没有下一页。 */
    static final String APPLIED_OPS_ORDER_LIMIT = " ORDER BY o.`op_id` ASC LIMIT ?";

    /** 计数行的周期截止（含）：period_key 落在 [floor, cutoff] 的行会被删。 */
    public record CounterCutoffs(int dayKey, int weekKey) {
    }

    /** 终结前在事务外读的不可变列（assetOpImmutable）。payload 只有帮徽买断退款要用。 */
    record Immutable(long playerId, long guildId, int stream, GuildAssetOpKind kind, int refId, int refCount, int periodKey,
                     long contributionDelta, long fundsDelta, byte[] payload) {
    }

    /** 对侧账加锁的结果：行在不在，决定记账还是计 orphan。 */
    private record Locks(boolean guildOk, boolean memberOk) {
    }

    /** 事务体的结局（只在成功返回前交给外层）。 */
    private record Terminated(boolean finalized, Counterparty counterparty) {
        static final Terminated NO = new Terminated(false, Counterparty.NONE);
    }

    /** 一批清理：候选数、删掉的行数、出错时的异常（已删的照样如实返回）。 */
    private record Batch(int candidates, long deleted, RuntimeException error) {
    }

    @FunctionalInterface
    private interface BatchRunner {
        Batch run();
    }

    private record CounterKey(long playerId, int kind, int refId, int periodKey) {
    }

    private final BackgroundTx tx;
    private final Listener listener;
    private final TerminalCleanupWatermark cleanupWatermark;
    private final boolean partitioned;
    private volatile Supplier<MergedZoneResolver> mergedZones = () -> MergedZoneResolver.of(Map.of());

    /**
     * @param tx       后台写事务基座（连接、语句超时上限、重跑钩子都在它里面）
     * @param listener 提交后的钩子（失效 / 指标 / 推送）；assetopfix 传只失效、不推送的实现
     */
    public JdbcGuildAssetStore(BackgroundTx tx, Listener listener) {
        this(tx, listener, TerminalCleanupWatermark.UNAVAILABLE);
    }

    public JdbcGuildAssetStore(BackgroundTx tx, Listener listener, TerminalCleanupWatermark cleanupWatermark) {
        this(tx, listener, cleanupWatermark, false);
    }

    /** @param partitioned 库里的表是否真按 player_id 分了区（TiDB）；false 时后台候选读整张表，结果一样、只是读得多 */
    public JdbcGuildAssetStore(BackgroundTx tx, Listener listener, TerminalCleanupWatermark cleanupWatermark, boolean partitioned) {
        this.tx = Objects.requireNonNull(tx, "tx");
        this.listener = Objects.requireNonNull(listener, "listener");
        this.cleanupWatermark = Objects.requireNonNull(cleanupWatermark, "cleanupWatermark");
        this.partitioned = partitioned;
    }

    /** 装配不停服合服的映射：回档检查按最终区收窄时，合进来的各区的帮会都算。 */
    public JdbcGuildAssetStore withMergedZones(Supplier<MergedZoneResolver> mergedZones) {
        this.mergedZones = Objects.requireNonNull(mergedZones, "mergedZones");
        return this;
    }

    // ================================================================ 领取

    @Override
    public List<OpKey> listDue(long nowMs, int limit, Deadline deadline) {
        return listDue(nowMs, limit, deadline, WorkShard.SqlFilter.ALL);
    }

    @Override
    public List<OpKey> listDue(long nowMs, int limit, Deadline deadline, WorkShard.SqlFilter owned) {
        if (limit <= 0 || owned.isNone()) {
            return List.of();
        }
        Deadline d = within(deadline, GuildLimits.ASSET_STORE_READ_BUDGET_MS);
        return tx.autocommit(d, db -> {
            List<OpKey> fresh = db.list(LIST_DUE_FRESH.sql(owned, partitioned), JdbcEconomyStore::readOpKey,
                    owned.argsThen(PENDING, nowMs, nowMs, GuildLimits.ASSET_FRESH_ATTEMPT_LIMIT, limit));
            if (fresh.size() >= limit) {
                return fresh;
            }
            // 两段是两次独立的非锁读，期间 attempts 可能从 2 跳到 3，同一行两段都出现：按主键去重，第一段排前
            Set<OpKey> merged = new LinkedHashSet<>(fresh);
            merged.addAll(db.list(LIST_DUE_AGED.sql(owned, partitioned), JdbcEconomyStore::readOpKey,
                    owned.argsThen(PENDING, nowMs, nowMs, GuildLimits.ASSET_FRESH_ATTEMPT_LIMIT, limit - fresh.size())));
            return List.copyOf(merged);
        });
    }

    @Override
    public ClaimResult claim(OpKey key, long nowMs, long leaseUntilMs, long poisonUntilMs, long token, Deadline deadline) {
        long opId = key.opId();
        if (token == 0) {
            throw new IllegalArgumentException("claim op " + id(opId) + ": token must be non-zero (0 = no lease)");
        }
        Deadline d = within(deadline, GuildLimits.ASSET_STORE_CLAIM_BUDGET_MS);
        int affected = tx.autocommit(d, db -> db.update(CLAIM, leaseUntilMs, token, nowMs, opId, key.playerId(), PENDING, nowMs));
        if (affected != 1) {
            return Lost.INSTANCE;
        }
        GuildAssetOpRow row = tx.autocommit(d, db -> db.one(JdbcEconomyStore.SELECT_ASSET_OP_BY_KEY, AssetOpColumns::scan,
                opId, key.playerId()));
        if (row == null) {
            // 刚 CAS 成功又查不到：只可能是被并发删了（清理只删终态行），按故障返回
            throw new DependencyException("claim guild_asset_op " + id(opId) + ": row vanished after claim");
        }
        // 回读的行必须仍是「我刚领到的未决行」：CAS 与回读是两条语句，中间可能被人工终结（它的 CAS 只看 status、不换令牌）。
        // 放在解 payload 之前：已终结的坏包行不该再被当成毒行推迟
        if (row.getStatusValue() != PENDING || row.getLeaseToken() != token) {
            return Lost.INSTANCE;
        }
        try {
            return new Claimed(AssetOp.of(row));
        } catch (InvalidProtocolBufferException e) {
            markPoison(key, token, nowMs, poisonUntilMs, d);
            return new Poisoned("op_id=" + id(opId) + ": " + e.getMessage());
        }
    }

    /**
     * 把毒行推迟到 poisonUntilMs（markPoison，asset_store.go:493-518）：短事务 O2 + O13（带令牌且仍 PENDING）。写失败只记日志：
     * 后果是下一轮再撞一次同一行（仍然跳过），不丢数据。
     */
    void markPoison(OpKey key, long token, long nowMs, long poisonUntilMs, Deadline deadline) {
        try {
            tx.run(BackgroundTx.Op.POISON, deadline, GuildLimits.BACKGROUND_TX_ATTEMPTS, t -> {
                if (!t.exists(JdbcEconomyStore.LOCK_ASSET_OP, key.opId(), key.playerId())) {
                    return null;
                }
                t.update(POISON, OUTCOME_UNKNOWN, poisonUntilMs, nowMs, key.opId(), key.playerId(), token, PENDING);
                return null;
            });
        } catch (RuntimeException e) {
            log.error("[GuildAsset] defer poison row failed op_id={}: {}", id(key.opId()), e.toString());
        }
    }

    // ================================================================ 重排

    /**
     * 显式 RC 短事务（G-C2）：首句 O2 主键点锁（V1；读不到 = 行已被清理，租约早已不在我手里 → LEASE_LOST），再带令牌 CAS（0 行 → LEASE_LOST）。
     * 截止取 min(1000 ms, settle)。
     */
    @Override
    public RescheduleResult reschedule(AssetOp op, long nextAttemptMs, AssetOpResult answer, long nowMs, Deadline settle) {
        int mayHaveSent = answer.local() ? 0 : 1;
        Deadline d = within(settle, GuildLimits.ASSET_STORE_READ_BUDGET_MS);
        return tx.run(BackgroundTx.Op.RESCHEDULE, d, GuildLimits.BACKGROUND_TX_ATTEMPTS, t -> {
            if (!t.exists(JdbcEconomyStore.LOCK_ASSET_OP, op.opId(), op.playerId())) {
                return RescheduleResult.LEASE_LOST;
            }
            return t.update(RESCHEDULE, nextAttemptMs, answer.durable() ? 1 : 0, answer.outcomeNumber(), answer.reason(), nowMs,
                    mayHaveSent, nowMs, op.opId(), op.playerId(), PENDING, op.leaseToken()) == 0
                    ? RescheduleResult.LEASE_LOST : RescheduleResult.RESCHEDULED;
        });
    }

    // ================================================================ 终结

    @Override
    public FinalizeResult finalizeOp(OpKey key, AssetOpStatus status, AssetOpResult result, long nowMs,
                                     DeliveryOrigin origin, Deadline settle) {
        Objects.requireNonNull(result, "result");
        Objects.requireNonNull(origin, "origin");
        if (status == null || !status.terminal() || status == AssetOpStatus.ABANDONED) {
            throw new IllegalArgumentException("finalize guild_asset_op " + id(key.opId()) + ": status " + status
                    + " is not a delivery outcome");
        }
        // reason_tip_id 只在 REJECTED 时写 scene 原因（玩家看得到的拒绝原因），其余写 0
        int reasonTip = status == AssetOpStatus.REJECTED ? result.reason() : 0;
        return terminate(key, status, nowMs, origin, settle, BackgroundTx.Op.FINALIZE, FINALIZE,
                AssetOpStatus.toRecord(status).getNumber(), result.outcomeNumber(), result.reason(), reasonTip, nowMs, nowMs,
                key.opId(), key.playerId(), PENDING);
    }

    @Override
    public FinalizeResult abandon(AssetOp op, long nowMs, Deadline deadline) {
        requireLease(op, "abandon");
        return terminate(new OpKey(op.opId(), op.playerId()), AssetOpStatus.ABANDONED, nowMs, DeliveryOrigin.LOOP, deadline,
                BackgroundTx.Op.ABANDON, ABANDON, ABANDONED, nowMs, nowMs, op.opId(), op.playerId(), PENDING, op.leaseToken());
    }

    @Override
    public boolean releaseLease(AssetOp op, long nowMs, Deadline deadline) {
        requireLease(op, "release lease of");
        return tx.autocommit(within(deadline, GuildLimits.ASSET_STORE_CLAIM_BUDGET_MS),
                db -> db.update(RELEASE_LEASE, nowMs, op.opId(), op.playerId(), PENDING, op.leaseToken())) == 1;
    }

    /** 令牌 0 在表里表示「没有租约」：拿它作条件会匹配一条从没被领过的行，等于不持租约就动手。 */
    private static void requireLease(AssetOp op, String what) {
        if (op.leaseToken() == 0) {
            throw new IllegalArgumentException(what + " op " + id(op.opId()) + ": lease is not held");
        }
    }

    @Override
    public FinalizeResult resolveManuallyIfQuiet(ManualResolution resolution, QuietWitness witness, long nowMs,
                                                 Deadline deadline) {
        Objects.requireNonNull(witness, "witness");
        String invalid = resolution.validate();
        if (invalid != null) {
            throw new IllegalArgumentException("manual resolve guild_asset_op " + id(resolution.opId()) + ": " + invalid);
        }
        OpKey key = keyOf(resolution.opId(), deadline);
        if (key == null) {
            log.error("[GuildAsset] {}: op_id={} does not exist, skipped", BackgroundTx.Op.MANUAL_RESOLVE.label(), id(resolution.opId()));
            return FinalizeResult.NOT_FINALIZED;
        }
        return terminate(key, resolution.status(), nowMs, DeliveryOrigin.MANUAL, deadline, BackgroundTx.Op.MANUAL_RESOLVE, RESOLVE,
                AssetOpStatus.toRecord(resolution.status()).getNumber(), resolution.operator(), resolution.reason(), nowMs, nowMs,
                key.opId(), key.playerId(), PENDING, witness.leaseUntilMs(), witness.lastSendMs(), witness.attempts());
    }

    /** 只带 op_id 的入口凑出完整主键；null = 没有这个 op_id。 */
    private OpKey keyOf(long opId, Deadline deadline) {
        List<Long> owners = tx.autocommit(within(deadline, GuildLimits.ASSET_STORE_READ_BUDGET_MS), db -> db.ids(SELECT_OWNER, opId));
        if (owners.size() > 1) {
            throw new DependencyException("guild_asset_op " + id(opId) + " belongs to more than one player (op_id is no longer unique)");
        }
        return owners.isEmpty() ? null : new OpKey(opId, owners.getFirst());
    }

    /**
     * 终结、人工终结与放弃的共同骨架（terminate，asset_store.go:657-742）；三者只差 CAS 语句。
     * 截止取 min(2000 ms, 调用方截止)；循环路径实际是 settle 的 700 ms。
     */
    private FinalizeResult terminate(OpKey key, AssetOpStatus status, long nowMs, DeliveryOrigin origin, Deadline deadline,
                                     BackgroundTx.Op op, String casSql, Object... casArgs) {
        long opId = key.opId();
        Deadline d = within(deadline, GuildLimits.ASSET_STORE_FINALIZE_BUDGET_MS);
        Immutable row = tx.autocommit(d, db -> db.one(SELECT_IMMUTABLE, rs -> new Immutable(GuildJdbc.u64(rs, 1),
                GuildJdbc.u64(rs, 2), GuildJdbc.u32(rs, 3), kindOf(rs.getInt(4)), GuildJdbc.u32(rs, 5), GuildJdbc.u32(rs, 6),
                GuildJdbc.u32(rs, 7), GuildJdbc.u64(rs, 8), GuildJdbc.u64(rs, 9), rs.getBytes(10)), opId, key.playerId()));
        if (row == null) {
            // 清理只删终态行：这里是数据被人工删了或 op_id 传错。不终结、不报错，让调用方继续下一行
            log.error("[GuildAsset] {}: op_id={} does not exist, skipped", op.label(), id(opId));
            return FinalizeResult.NOT_FINALIZED;
        }
        Terminated done = tx.run(op, d, GuildLimits.BACKGROUND_TX_ATTEMPTS, t -> {
            Locks locks = lockCounterparty(t, row, status);
            // op 行主键点锁（V1）：排在对侧账的 G / M / Q 之后（O 在锁序里靠后）、CAS 之前。读不到 = 已被清理，与 CAS 落空同义
            if (!t.exists(JdbcEconomyStore.LOCK_ASSET_OP, opId, key.playerId())) {
                return Terminated.NO;
            }
            if (t.update(casSql, casArgs) != 1) {
                return Terminated.NO; // 已被别的副本 / 人工终结：不是错误，也不做对侧账
            }
            return new Terminated(true, applyCounterparty(t, opId, row, status, locks, nowMs));
        });
        if (!done.finalized()) {
            return FinalizeResult.NOT_FINALIZED;
        }
        Counterparty c = done.counterparty();
        FinalizedOp finalized = new FinalizedOp(opId, row.playerId(), row.guildId(), row.kind(), status, origin,
                c.orphan() != null && c.orphan().refundQueued());
        afterCommit(finalized, row, c);
        return new FinalizeResult(true, finalized, c);
    }

    /** 提交后的副作用（只在本次终结时；事务可能被重跑，所以不在体里做）。钩子的异常只记日志：终结已经生效。 */
    private void afterCommit(FinalizedOp op, Immutable row, Counterparty c) {
        try {
            if (c.orphan() != null) {
                listener.orphan(c.orphan());
                logOrphan(op, row, c.orphan());
            }
            if (c.unknownKind()) {
                log.error("[GuildAsset] unknown kind={}, finalized without counterparty op_id={} status={}", row.kind(), id(op.opId()),
                        op.status().label());
            }
            if (c.touched()) {
                listener.invalidate(Invalidation.of(GuildTxOp.ASSET_FINALIZE, row.guildId(), row.playerId()));
            }
            listener.finalized(op);
        } catch (RuntimeException e) {
            log.error("[GuildAsset] op_id={} is finalized, but an after-commit hook failed: {}", id(op.opId()), e.toString());
        }
    }

    private static void logOrphan(FinalizedOp op, Immutable row, Orphan orphan) {
        if (orphan == Orphan.EMBLEM_REFUND_NOT_DELIVERED) {
            // 欠玩家的真实灵石连自动退款也没送到，每一次都要人工补发；金额就是这条指令的 payload
            log.error("[GuildAsset] refund was not delivered, manual compensation required kind={} what={} op_id={} player_id={} guild_id={} "
                    + "ref_id={} status={}", orphan.kind(), orphan.what(), id(op.opId()), id(row.playerId()), id(row.guildId()),
                    Integer.toUnsignedString(row.refId()), op.status().label());
            return;
        }
        log.info("[GuildAsset] {} kind={} what={} op_id={} player_id={} guild_id={} funds={} contribution={} status={}",
                orphan.refundQueued() ? "player was charged but the purchase has no destination, refund queued"
                        : "no counterparty to book", orphan.kind(), orphan.what(), id(op.opId()), id(row.playerId()), id(row.guildId()),
                id(row.fundsDelta()), id(row.contributionDelta()), op.status().label());
    }

    /**
     * 按锁序先锁对侧账要改的行（lockCounterparty，asset_store.go:779-819），在 op 行点锁与 CAS 之前：
     * <ul>
     *   <li>DONATE + APPLIED：G14 锁帮会行；帮会在才 M1 锁成员行（按 op.guild_id 找——D2：结算一律记给发起时绑定的帮会）；</li>
     *   <li>SHOP + 要退的终态（{@link AssetOpStatus#refundsCounterparty}）：M1 锁成员行（要退帮贡）；</li>
     *   <li>要退次数 / 退限购（{@link AssetOpDecisions#counterRefund} 为真）：最后锁 Q5（p, op 的流）作计数行守卫（C6）。缺行不算错：
     *       守卫只管锁序，在这里拒绝会让这条指令永远停在 PENDING。</li>
     * </ul>
     */
    private static Locks lockCounterparty(GuildJdbc t, Immutable row, AssetOpStatus status) throws SQLException {
        boolean guildOk = false;
        boolean memberOk = false;
        if (row.kind() == GuildAssetOpKind.GUILD_ASSET_OP_KIND_DONATE && status == AssetOpStatus.APPLIED) {
            guildOk = t.exists(LOCK_GUILD_FUNDS, row.guildId());
            if (guildOk) {
                memberOk = t.exists(JdbcGuildStore.LOCK_MEMBER_ROLE, row.guildId(), row.playerId());
            }
        } else if (row.kind() == GuildAssetOpKind.GUILD_ASSET_OP_KIND_SHOP && status.refundsCounterparty()) {
            memberOk = t.exists(JdbcGuildStore.LOCK_MEMBER_ROLE, row.guildId(), row.playerId());
        } else if (row.kind() == GuildAssetOpKind.GUILD_ASSET_OP_KIND_EMBLEM_UNLOCK && status == AssetOpStatus.APPLIED) {
            guildOk = t.exists(LOCK_GUILD_FUNDS, row.guildId());
        }
        if (refundOf(row, status).isPresent()) {
            t.exists(LOCK_SEQ_GUARD, row.playerId(), row.stream());
        }
        return new Locks(guildOk, memberOk);
    }

    /**
     * 对侧账（applyCounterparty，asset_store.go:834-905；guild-economy-spec §2.8 的表）。增量为 0 的列跳过：useAffectedRows 下「加 0」
     * 影响 0 行，会被「恰好一行」的自检误判。
     */
    private static Counterparty applyCounterparty(GuildJdbc t, long opId, Immutable row, AssetOpStatus status, Locks locks, long nowMs)
            throws SQLException {
        // 部分发放只 CAS、转人工补偿，不退次数不退帮贡。追杀令托管除外：它的对侧不是账而是追杀令自己的状态，什么都不做就永远停在
        // 「扣款确认中」，到期收尾与保留期清理都不认这个状态，还占着这个目标唯一的名额
        if (status == AssetOpStatus.APPLIED_PARTIAL && row.kind() != GuildAssetOpKind.GUILD_ASSET_OP_KIND_BOUNTY_ESCROW) {
            return Counterparty.NONE;
        }
        boolean refunded = status.refundsCounterparty();
        boolean touched = false;
        Orphan orphan = null;
        boolean unknownKind = false;
        switch (row.kind()) {
            case GUILD_ASSET_OP_KIND_DONATE -> {
                if (status == AssetOpStatus.APPLIED) {
                    if (!locks.guildOk()) {
                        return new Counterparty(false, Orphan.DONATE_GUILD_GONE, false);
                    }
                    if (row.fundsDelta() != 0) {
                        t.updateExactlyOne("帮会 " + id(row.guildId()) + " 记资金", CREDIT_GUILD_FUNDS, row.fundsDelta(),
                                row.guildId());
                        touched = true;
                    }
                    if (!locks.memberOk()) {
                        return new Counterparty(touched, Orphan.DONATE_MEMBER_GONE, false);
                    }
                    if (row.contributionDelta() != 0) {
                        t.updateExactlyOne("成员 " + id(row.playerId()) + " @ " + id(row.guildId()) + " 记帮贡",
                                CREDIT_CONTRIBUTION, row.contributionDelta(), row.contributionDelta(), row.guildId(),
                                row.playerId());
                        touched = true;
                    }
                }
            }
            case GUILD_ASSET_OP_KIND_SHOP -> {
                if (refunded) {
                    if (!locks.memberOk()) {
                        orphan = Orphan.SHOP_REFUND_MEMBER_GONE;
                    } else if (row.contributionDelta() != 0) {
                        t.updateExactlyOne("成员 " + id(row.playerId()) + " @ " + id(row.guildId()) + " 退帮贡",
                                REFUND_CONTRIBUTION, row.contributionDelta(), row.guildId(), row.playerId());
                        touched = true;
                    }
                }
            }
            case GUILD_ASSET_OP_KIND_ACTIVITY_REWARD,
                    GUILD_ASSET_OP_KIND_WAR_REWARD,
                    GUILD_ASSET_OP_KIND_BOUNTY_PAYOUT -> {
                // 只 CAS：帮贡与资金在入队事务里已记完，无需回退对侧
            }
            case GUILD_ASSET_OP_KIND_BOUNTY_ESCROW -> {
                // 没扣成或只扣到一部分都置 ESCROW_FAILED(6)，与到期退款终态 EXPIRED(5) 严格隔离（r2-gw#2）。
                int nextBountyStatus = status == AssetOpStatus.APPLIED
                        ? GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_ACTIVE_VALUE
                        : GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_ESCROW_FAILED_VALUE;
                long resolvedMs = status == AssetOpStatus.APPLIED ? 0L : nowMs;
                t.update("UPDATE guild_war_bounty SET status = ?, resolved_at_ms = ? WHERE escrow_op_id = ? AND status = ?",
                        nextBountyStatus, resolvedMs, opId,
                        GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_ESCROW_PENDING_VALUE);
                touched = true;
            }
            case GUILD_ASSET_OP_KIND_EMBLEM_UNLOCK -> {
                if (status == AssetOpStatus.APPLIED) {
                    if (!locks.guildOk()) {
                        orphan = Orphan.EMBLEM_GUILD_GONE;
                    } else if (row.refId() < 1 || row.refId() > GuildLimits.MAX_GUILD_EMBLEM_ID) {
                        orphan = Orphan.EMBLEM_UNKNOWN;
                    } else {
                        t.update(UNLOCK_GUILD_EMBLEM, 1L << (row.refId() - 1), row.refId(), row.guildId());
                        touched = true;
                    }
                }
            }
            case GUILD_ASSET_OP_KIND_EMBLEM_REFUND -> {
                if (refunded) {
                    orphan = Orphan.EMBLEM_REFUND_NOT_DELIVERED;
                }
            }
            default -> unknownKind = true;
        }
        // 退次数 / 退限购：与 lockCounterparty 的 Q 守卫同一个判定，计数行仍是最后一张表（限购属于玩家：成员在不在都退）
        Optional<CounterRefund> refund = refundOf(row, status);
        if (refund.isPresent()) {
            t.update(REFUND_COUNTER, refund.get().count(), refund.get().count(), nowMs, row.playerId(),
                    refund.get().kind().getNumber(), row.refId(), row.periodKey());
        }
        if (orphan != null && orphan.refundQueued()) {
            // 只看状态，这条指令与真的解锁了没有区别；待退款行转成退款指令之后就删了，也不能靠它判断
            t.updateExactlyOne("set not-placed reason on op " + id(opId), SET_NOT_PLACED_REASON,
                    orphan == Orphan.EMBLEM_GUILD_GONE ? GuildTips.GUILD_NOT_FOUND : GuildTips.EMBLEM_INVALID, opId, row.playerId());
            EmblemRefundOwedStore.insertTx(t, row.playerId(), opId, row.guildId(), row.refId(), row.payload(), nowMs);
        }
        return new Counterparty(touched, orphan, unknownKind);
    }

    private static Optional<CounterRefund> refundOf(Immutable row, AssetOpStatus status) {
        return AssetOpDecisions.counterRefund(row.kind(), row.refCount(), row.periodKey(), status);
    }

    // ================================================================ 读

    @Override
    public List<OpKey> listPendingByPlayer(long playerId, Deadline deadline) {
        return tx.autocommit(within(deadline, GuildLimits.ASSET_STORE_READ_BUDGET_MS),
                db -> db.list(LIST_PENDING_BY_PLAYER, JdbcEconomyStore::readOpKey, playerId, PENDING, 2 * GuildLimits.ASSET_OP_MAX_PENDING));
    }

    @Override
    public List<OpKey> listAbandonCandidates(long createdBeforeMs, long afterOpId, int limit, Deadline deadline,
                                             WorkShard.SqlFilter owned) {
        // 截止时刻按无符号绑定：时钟错得早于放弃年龄时是负数，会把所有行都选进来
        if (createdBeforeMs <= 0 || limit <= 0 || owned.isNone()) {
            return List.of();
        }
        return tx.autocommit(within(deadline, GuildLimits.ASSET_STORE_READ_BUDGET_MS),
                db -> db.list(LIST_ABANDON_CANDIDATES.sql(owned, partitioned), JdbcEconomyStore::readOpKey,
                        owned.argsThen(PENDING, createdBeforeMs, afterOpId, limit)));
    }

    @Override
    public List<PendingGroup> pendingByClass(Deadline deadline) {
        return tx.autocommit(within(deadline, GuildLimits.ASSET_STORE_READ_BUDGET_MS), db -> db.list(PENDING_BY_CLASS,
                rs -> new PendingGroup(rs.getInt(1), PendingClass.values()[rs.getInt(2)], rs.getLong(3), GuildJdbc.u64(rs, 4)),
                PENDING, GuildLimits.ASSET_PENDING_AGE_SCAN_ROWS));
    }

    @Override
    public Optional<GuildAssetOpRow> getOp(long opId, Deadline deadline) {
        OpKey key = keyOf(opId, deadline);
        return key == null ? Optional.empty() : Optional.ofNullable(tx.autocommit(
                within(deadline, GuildLimits.ASSET_STORE_READ_BUDGET_MS),
                db -> db.one(JdbcEconomyStore.SELECT_ASSET_OP_BY_KEY, AssetOpColumns::scan, opId, key.playerId())));
    }

    @Override
    public List<GuildAssetOpRow> listStuck(long createdBeforeMs, int limit, Deadline deadline) {
        if (limit <= 0) {
            return List.of();
        }
        return tx.autocommit(within(deadline, GuildLimits.ASSET_STORE_READ_BUDGET_MS),
                db -> db.list(LIST_STUCK, AssetOpColumns::scan, PENDING, createdBeforeMs, limit));
    }

    // ================================================================ 清理

    @Override
    public CleanupReport cleanupOnce(long nowMs, Duration terminalRetention, Duration counterRetention) {
        return cleanupOnce(nowMs, terminalRetention, counterRetention, WorkShard.SqlFilter.ALL);
    }

    @Override
    public CleanupReport cleanupOnce(long nowMs, Duration terminalRetention, Duration counterRetention,
                                     WorkShard.SqlFilter owned) {
        if (terminalRetention.isNegative() || terminalRetention.isZero() || counterRetention.isNegative()
                || counterRetention.isZero()) {
            throw new IllegalArgumentException("guild asset cleanup: retention must be positive (terminal=" + terminalRetention
                    + " counter=" + counterRetention + ")");
        }
        if (owned.isNone()) {
            return new CleanupReport(0, 0, 0);
        }
        long terminalMs = terminalRetention.toMillis();
        long opCutoffMs = Long.compareUnsigned(nowMs, terminalMs) > 0 ? nowMs - terminalMs : 0;
        CounterCutoffs cutoffs = counterCleanupCutoffs(nowMs, counterRetention.toMillis());

        List<RuntimeException> errors = new ArrayList<>();
        long ops = 0;
        long clientRequests = 0;
        if (opCutoffMs > 0) {
            // 去重记录排在终态行之前、同一个截止（见接口注释）
            clientRequests = cleanupInBatches(CleanupTable.CLIENT_REQUEST, () -> cleanupClientRequestsBatch(opCutoffMs, owned), errors);
            try {
                // 先记水位再删；推进失败只跳过终态，去重记录与计数行仍照常清理（同基线）。
                cleanupWatermark.advance(opCutoffMs, Deadline.after(GuildLimits.ASSET_STORE_READ_BUDGET_MS));
                ops = cleanupInBatches(CleanupTable.ASSET_OP, () -> cleanupTerminalOpsBatch(opCutoffMs, owned), errors);
            } catch (RuntimeException e) {
                errors.add(new DependencyException("跳过终态指令清理：水位未获推进确认", e));
            }
        }
        long counters = cleanupInBatches(CleanupTable.DAILY_COUNTER,
                () -> cleanupCountersBatch(GuildLimits.DAY_KEY_FLOOR, cutoffs.dayKey(), owned), errors);
        counters += cleanupInBatches(CleanupTable.DAILY_COUNTER,
                () -> cleanupCountersBatch(GuildLimits.WEEK_KEY_FLOOR, cutoffs.weekKey(), owned), errors);
        if (!errors.isEmpty()) {
            DependencyException failure = new DependencyException("guild asset cleanup failed (deleted ops=" + ops
                    + " counters=" + counters + " client_requests=" + clientRequests + ")", errors.getFirst());
            for (int i = 1; i < errors.size(); i++) {
                failure.addSuppressed(errors.get(i));
            }
            throw failure;
        }
        return new CleanupReport(ops, counters, clientRequests);
    }

    /**
     * 计数行清理的日键 / 周键截止（含；counterCleanupCutoffs，asset_store.go:1042-1048）：截止时刻 = {@code now − max(retention, 8 天)}。
     * 8 天保证上一周期在切周 / 切日后至少再留 24 h，不与在途预留的带上限 upsert 相遇（C5 补遗：相差 7 天的两个时刻必落在相邻两个游戏周）；
     * 夹紧放在这里而不只靠配置校验，绕过配置直接调也删不到上一周期。纯函数。
     */
    public static CounterCutoffs counterCleanupCutoffs(long nowMs, long retentionMs) {
        long cutoffMs = nowMs - Math.max(retentionMs, GuildLimits.MIN_COUNTER_CLEANUP_AGE_MS);
        return new CounterCutoffs(GameDay.dayKey(cutoffMs), GameDay.weekKey(cutoffMs));
    }

    /**
     * 反复跑同一类的批，直到某批候选不足 500、达到 20 批、出错或线程被中断（cleanupInBatches，asset_store.go:1054-1078）。判「还有没有
     * 下一批」看候选数而不是删除数：复核落空的候选下一次不会再读到。
     */
    private long cleanupInBatches(CleanupTable table, BatchRunner batch, List<RuntimeException> errors) {
        long total = 0;
        for (int i = 0; i < GuildLimits.CLEANUP_MAX_BATCHES; i++) {
            if (Thread.currentThread().isInterrupted()) {
                errors.add(new DependencyException("cleanup " + table.label() + " interrupted"));
                return total;
            }
            Batch b = batch.run();
            if (b.deleted() > 0) {
                total += b.deleted();
                notifyDeleted(table, b.deleted());
            }
            if (b.error() != null) {
                errors.add(b.error());
                return total;
            }
            if (b.candidates() < GuildLimits.CLEANUP_BATCH_SIZE) {
                return total;
            }
            try {
                Thread.sleep(GuildLimits.CLEANUP_BATCH_PAUSE_MS); // 批间让路给业务写事务
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                errors.add(new DependencyException("cleanup " + table.label() + " interrupted", e));
                return total;
            }
        }
        return total;
    }

    private void notifyDeleted(CleanupTable table, long n) {
        try {
            listener.cleanupDeleted(table, n);
        } catch (RuntimeException e) {
            log.error("[GuildAsset] cleanup counter hook failed: {}", e.toString());
        }
    }

    @Override
    public long terminalCleanupWatermark(Deadline deadline) {
        return cleanupWatermark.read(within(deadline, GuildLimits.ASSET_STORE_READ_BUDGET_MS));
    }

    /** 普通读至多 500 个保留期外的四种终态行主键（op_id 升序），逐行短事务点锁 + 点删并复核条件。 */
    private Batch cleanupTerminalOpsBatch(long cutoffMs, WorkShard.SqlFilter owned) {
        List<OpKey> keys;
        try {
            keys = tx.autocommit(Deadline.after(GuildLimits.ASSET_STORE_READ_BUDGET_MS), db -> db.list(
                    LIST_CLEANUP_TERMINAL_OPS.sql(owned, partitioned), JdbcEconomyStore::readOpKey,
                    owned.argsThen(APPLIED, REJECTED, ABORTED, ABANDONED, cutoffMs, GuildLimits.CLEANUP_BATCH_SIZE)));
        } catch (RuntimeException e) {
            return new Batch(0, 0, e);
        }
        long deleted = 0;
        for (OpKey k : keys) {
            try {
                deleted += cleanupDelete(JdbcEconomyStore.LOCK_ASSET_OP, new Object[] {k.opId(), k.playerId()}, CLEANUP_TERMINAL_OP,
                        k.opId(), k.playerId(), APPLIED, REJECTED, ABORTED, ABANDONED, cutoffMs);
            } catch (RuntimeException e) {
                return new Batch(keys.size(), deleted, e);
            }
        }
        return new Batch(keys.size(), deleted, null);
    }

    /** 客户端幂等键去重记录的主键。 */
    private record ClientRequestKey(long playerId, long clientRequestId) {
    }

    /** 普通读至多 500 个 created_ms 早于截止的去重记录主键（按创建时刻升序），逐行短事务点锁 + 点删并复核（基线 cleanupClientRequestsBatch）。 */
    private Batch cleanupClientRequestsBatch(long cutoffMs, WorkShard.SqlFilter owned) {
        List<ClientRequestKey> keys;
        try {
            keys = tx.autocommit(Deadline.after(GuildLimits.ASSET_STORE_READ_BUDGET_MS), db -> db.list(
                    LIST_CLEANUP_CLIENT_REQUESTS.sql(owned, partitioned),
                    rs -> new ClientRequestKey(GuildJdbc.u64(rs, 1), GuildJdbc.u64(rs, 2)),
                    owned.argsThen(cutoffMs, GuildLimits.CLEANUP_BATCH_SIZE)));
        } catch (RuntimeException e) {
            return new Batch(0, 0, e);
        }
        long deleted = 0;
        for (ClientRequestKey k : keys) {
            try {
                deleted += cleanupDelete(LOCK_CLEANUP_CLIENT_REQUEST, new Object[] {k.playerId(), k.clientRequestId()},
                        CLEANUP_CLIENT_REQUEST, k.playerId(), k.clientRequestId(), cutoffMs);
            } catch (RuntimeException e) {
                return new Batch(keys.size(), deleted, e);
            }
        }
        return new Batch(keys.size(), deleted, null);
    }

    /**
     * 普通读至多 500 个 period_key 落在 [floor, cutoff] 的计数行主键，逐行短事务点锁 + 点删并复核范围。前提：cutoff 来自
     * {@link #counterCleanupCutoffs}，从不删到仍可能被在途预留 upsert 写的上一周期行。
     */
    private Batch cleanupCountersBatch(int floor, int cutoff, WorkShard.SqlFilter owned) {
        List<CounterKey> keys;
        try {
            keys = tx.autocommit(Deadline.after(GuildLimits.ASSET_STORE_READ_BUDGET_MS), db -> db.list(
                    LIST_CLEANUP_COUNTERS.sql(owned, partitioned),
                    rs -> new CounterKey(GuildJdbc.u64(rs, 1), rs.getInt(2), GuildJdbc.u32(rs, 3), GuildJdbc.u32(rs, 4)),
                    owned.argsThen(floor, cutoff, GuildLimits.CLEANUP_BATCH_SIZE)));
        } catch (RuntimeException e) {
            return new Batch(0, 0, e);
        }
        long deleted = 0;
        for (CounterKey k : keys) {
            try {
                deleted += cleanupDelete(LOCK_CLEANUP_COUNTER, new Object[] {k.playerId(), k.kind(), k.refId(), k.periodKey()},
                        CLEANUP_COUNTER, k.playerId(), k.kind(), k.refId(), k.periodKey(), floor, cutoff);
            } catch (RuntimeException e) {
                return new Batch(keys.size(), deleted, e);
            }
        }
        return new Batch(keys.size(), deleted, null);
    }

    /**
     * 一个 RC 短事务删一行（execCleanupDelete，asset_store.go:1157-1202）：先完整主键点锁（不带复核条件），再带复核条件的主键点删；
     * 返回删掉的行数（0 或 1）。尝试 1 次（失败的行下一轮再删），2 s 上限。超过 1 行只可能是 WHERE 写坏了，整体回滚并报错。
     */
    private int cleanupDelete(String lockSql, Object[] lockArgs, String deleteSql, Object... args) {
        return tx.run(BackgroundTx.Op.CLEANUP, Deadline.after(GuildLimits.CLEANUP_STMT_BUDGET_MS), 1, t -> {
            if (!t.exists(lockSql, lockArgs)) {
                return 0; // 已被别的副本删掉
            }
            int n = t.update(deleteSql, args);
            if (n > 1) {
                throw new GuildStoreException(GuildStoreException.Kind.ROW_COUNT_MISMATCH,
                        "清理点删删掉了 " + n + " 行（WHERE 已不是完整主键等值）");
            }
            return n;
        });
    }

    // ================================================================ 回档检查

    @Override
    public AppliedOpsPage listAppliedSince(AppliedOpsQuery q, Deadline deadline) {
        String invalid = q.invalidReason();
        if (invalid != null) {
            throw new IllegalArgumentException("list applied guild_asset_op: " + invalid);
        }
        Set<Integer> zones = q.zoneId() == 0 ? Set.of() : mergedZones.get().memberZonesOf(q.zoneId());
        String sql = appliedOpsSql(q.playerIds().size(), zones.size());
        Object[] args = appliedOpsArgs(q, zones);
        List<AppliedOpBrief> rows = tx.autocommit(deadline, db -> db.list(sql, rs -> new AppliedOpBrief(GuildJdbc.u64(rs, 1),
                GuildJdbc.u64(rs, 2), GuildJdbc.u64(rs, 3), GuildJdbc.u32(rs, 4), rs.getInt(5), rs.getInt(6),
                GuildJdbc.u64(rs, 7), GuildJdbc.u64(rs, 8), GuildJdbc.u64(rs, 9)), args));
        // 取回 limit + 1 行 = 还有下一页：丢掉多取的那一行，游标 = 第 limit 行的 op_id
        if (rows.size() > q.limit()) {
            List<AppliedOpBrief> page = rows.subList(0, q.limit());
            return new AppliedOpsPage(page, page.getLast().opId());
        }
        return new AppliedOpsPage(rows, 0);
    }

    /** 按玩家数与要匹配的原始区数（0 = 不按 zone 收窄）拼出完整语句（appliedOpsSQL）。只拼结构，不拼任何值。 */
    static String appliedOpsSql(int playerCount, int zoneCount) {
        StringBuilder b = new StringBuilder(APPLIED_OPS_SELECT);
        if (zoneCount > 0) {
            b.append(APPLIED_OPS_ZONE_JOIN);
        }
        b.append(APPLIED_OPS_WHERE_HEAD).append(JdbcGuildStore.placeholders(playerCount)).append(APPLIED_OPS_WHERE_TAIL);
        if (zoneCount > 0) {
            b.append(APPLIED_OPS_ZONE_FILTER_HEAD).append(JdbcGuildStore.placeholders(zoneCount)).append(APPLIED_OPS_ZONE_FILTER_TAIL);
        }
        return b.append(APPLIED_OPS_ORDER_LIMIT).toString();
    }

    /** 与 {@link #appliedOpsSql} 的占位符一一对应（appliedOpsArgs）。{@code zones} 是要匹配的原始区，空 = 不按 zone 收窄。 */
    static Object[] appliedOpsArgs(AppliedOpsQuery q, Set<Integer> zones) {
        List<Object> args = new ArrayList<>(q.playerIds().size() + zones.size() + 5);
        args.add(APPLIED);
        args.add(APPLIED_PARTIAL);
        args.add(q.sinceMs());
        args.addAll(q.playerIds());
        args.add(q.afterOpId());
        args.addAll(zones);
        args.add(q.limit() + 1);
        return args.toArray();
    }

    // ================================================================ 小工具

    /** {@code min(调用方截止的剩余, budget)} 的新截止。 */
    private static Deadline within(Deadline caller, long budgetMs) {
        return Deadline.after(Math.min(caller.remainingMillis(), budgetMs));
    }

    private static GuildAssetOpKind kindOf(int value) {
        GuildAssetOpKind kind = GuildAssetOpKind.forNumber(value);
        return kind == null ? GuildAssetOpKind.UNRECOGNIZED : kind;
    }

    private static String id(long unsigned) {
        return Long.toUnsignedString(unsigned);
    }
}
