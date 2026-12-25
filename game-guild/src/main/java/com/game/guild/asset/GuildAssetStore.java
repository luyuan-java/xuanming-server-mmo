package com.game.guild.asset;

import com.game.common.deadline.Deadline;
import com.game.guild.asset.AssetOpMetrics.PendingClass;
import com.game.guild.store.Invalidation;
import com.game.guild.store.pb.GuildAssetOpKind;
import com.game.guild.store.pb.GuildAssetOpRow;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 帮会资产指令账本的后台 Store（基线 asset_store.go 的 GuildAssetStore = assetop.Store + ManualResolver + PendingAgeReader，外加
 * asset_op_divergence_repo.go；guild-economy-spec §2.6–§2.8、§2.11–§2.13、§7.1「资产 Store」）。它回答四件事：哪些行到期了
 * （{@link #listDue}）、这一行归我处理（{@link #claim}）、这一轮没结论改天再来（{@link #reschedule}）、结论定了一次性落库并做对侧账
 * （{@link #finalizeOp} / {@link #resolveManuallyIfQuiet}）。另有未决行按类的读数、assetopfix 的两个读、清理与回档检查的只读查询。
 *
 * <p><b>纪律</b>：
 * <ul>
 *   <li>后台写一律经 {@code BackgroundTx}（RC；1213 / 9007 / 1205 都重跑，3 次；清理每行 1 次），<b>不</b>走请求路径的 GuildTx；</li>
 *   <li>对 op 行的每个悲观写者（重排、毒行、终结、人工终结、清理）在带复核条件的写之前，先在同一事务里跑完整主键点锁（TiDB 规则 V1）；
 *       <b>领取保留自动提交、不许包进事务</b>（asset_store.go:54-59）；</li>
 *   <li>终结与人工终结都同写 {@code next_attempt_ms = now}：终态行的 next_attempt_ms 就是终结时刻，清理判龄与回档检查都依赖它
 *       （漏写 = 回档检查漏行，fail-open）；</li>
 *   <li>结算一律记给发起时绑定的帮会（op.guild_id，D2），不看玩家此刻在哪个帮；唯一会退钱的是帮徽买断扣到账却没处置（{@link Orphan#refundQueued}）；</li>
 *   <li>副作用（orphan 计数、日志、缓存失效、终结回调）只在提交之后发（事务可能被重跑）。</li>
 * </ul>
 * 时刻一律由调用方给（循环 / CLI 的时钟），Store 不读墙钟（清理的 now 同样由调用方给）。截止时刻：各方法取
 * {@code min(自身子预算, 调用方给的截止)}；循环的 settle 截止只有 700 ms 且不随请求取消。线程安全；全部方法阻塞（JDBC），
 * 只在后台 worker / settle 执行器 / 清理线程 / CLI 主线程上调用。
 *
 * <p>失败语义：SQL 故障 / 截止用尽抛 {@link Deadline.DependencyException}；写入自检失败抛 {@code GuildStoreException}；入参违约在碰库之前抛
 * {@link IllegalArgumentException}。租约丢失、CAS 落空、毒行都不是故障，以结果返回。
 */
public interface GuildAssetStore {

    /**
     * 一行指令的完整主键 (op_id, player_id)：表在 TiDB 上按 player_id 分区，少了玩家号就要把 64 个分区各查一遍。
     * 自然序 = 一个事务里给多行取锁的唯一次序（两列都按无符号比）。
     */
    record OpKey(long opId, long playerId) implements Comparable<OpKey> {
        @Override
        public int compareTo(OpKey other) {
            int byOp = Long.compareUnsigned(opId, other.opId);
            return byOp != 0 ? byOp : Long.compareUnsigned(playerId, other.playerId);
        }
    }

    // ================================================================ 领取

    /** 领取的结局（基线 (Op, bool, error) 的三种情形）。 */
    sealed interface ClaimResult permits Claimed, Lost, Poisoned {
    }

    /** 领到了：回读的行仍是 PENDING 且令牌是本次的。 */
    record Claimed(AssetOp op) implements ClaimResult {
        public Claimed {
            Objects.requireNonNull(op, "op");
        }
    }

    /** 没领到：已被别的副本领走、已终结，或 CAS 之后回读发现已被人工终结 / 令牌已换（不下发）。 */
    record Lost() implements ClaimResult {
        public static final Lost INSTANCE = new Lost();
    }

    /**
     * 毒行：payload 为空或解不开（ErrPoisonRow）。Store 已把它推迟到调用方给的 poisonUntilMs、放掉租约、last_outcome 记 UNKNOWN；
     * 循环计 {@code claim{poison}} 与 {@code store_errors{decode}} 后继续下一行。
     *
     * @param cause 解码失败的原因（只进日志）
     */
    record Poisoned(String cause) implements ClaimResult {
    }

    // ================================================================ 重排

    /** 重排的结局。 */
    enum RescheduleResult {
        /** 已写回：attempts + 1、next_attempt_ms、清租约（以及答复的 durable / last_outcome / last_reason）。 */
        RESCHEDULED,
        /**
         * 租约已被别的副本接管（ErrLeaseLost）：本次结果一个字都没写进去。不是故障、不重试，但必须计
         * {@code reschedule_lost_total}——返回成功会把「我的结果被丢弃」伪装成成功。
         */
        LEASE_LOST
    }

    // ================================================================ 终结

    /** 对侧账无处可记的情形（orphan 指标的两个 label 都取自这里的固定集合，不带任何 id）。 */
    enum Orphan {
        /** 捐献扣款成功，但绑定的帮会已解散：资金与帮贡都记不上。 */
        DONATE_GUILD_GONE("donate", "guild_gone"),
        /** 捐献扣款成功，帮会还在但捐献者已离帮：只记资金、跳过帮贡。 */
        DONATE_MEMBER_GONE("donate", "member_gone"),
        /** 兑换被永久拒绝，但兑换者已不是该帮成员：帮贡退不回去（限购照退）。 */
        SHOP_REFUND_MEMBER_GONE("shop", "refund_member_gone"),
        /** 帮徽买断扣到账，但绑定的帮会已解散：徽记没处置，同一事务记待退款行，原额自动退回。 */
        EMBLEM_GUILD_GONE("emblem_unlock", "guild_gone"),
        /** 帮徽买断扣到账，但指令行的徽记编号无效（行被改坏，或编号上限在途中被调小）：同上。 */
        EMBLEM_UNKNOWN("emblem_unlock", "emblem_unknown"),
        /** 帮徽买断的原额退款没送到（被拒 / 放弃）：欠玩家的灵石只剩人工补发。 */
        EMBLEM_REFUND_NOT_DELIVERED("emblem_refund", "not_delivered");

        private final String kind;
        private final String what;

        Orphan(String kind, String what) {
            this.kind = kind;
            this.what = what;
        }

        /** {@code kind} label。 */
        public String kind() {
            return kind;
        }

        /** {@code what} label。 */
        public String what() {
            return what;
        }

        /** 灵石已扣而徽记没处置：终结的同一事务已记待退款行（{@link com.game.guild.store.EmblemRefundOwedStore}），不需要人工。 */
        public boolean refundQueued() {
            return this == EMBLEM_GUILD_GONE || this == EMBLEM_UNKNOWN;
        }
    }

    /**
     * 对侧账做了什么（counterpartyOutcome，asset_store.go:648-655）。
     *
     * @param touched     改过 guild 或 guild_member 行 → 提交后失效 guild(G) 与 p 的映射（op = asset_finalize）
     * @param orphan      非 null = 无处可记（提交后计 orphan 指标、打 INFO）
     * @param unknownKind kind 不认识：只做了 CAS（提交后打 ERROR）
     */
    record Counterparty(boolean touched, Orphan orphan, boolean unknownKind) {
        public static final Counterparty NONE = new Counterparty(false, null, false);
    }

    /**
     * 一次<b>本次</b>终结的摘要（FinalizedOp，asset_store.go:331-336），供提交后的推送使用。
     *
     * @param origin       谁触发的（E9）：同步投递的结果玩家已在回包里看到，推送据此决定要不要再告诉本人
     * @param refundQueued 帮徽买断扣到账却没处置、已记待退款（{@link Orphan#refundQueued}）；取自本次事务的结论，推送不必重读帮会去猜
     */
    record FinalizedOp(long opId, long playerId, long guildId, GuildAssetOpKind kind, AssetOpStatus status,
                       DeliveryOrigin origin, boolean refundQueued) {
    }

    /**
     * 终结 / 人工终结的结果（spec §7.3：{@code (finalized, counterpartyOutcome)}）。
     *
     * @param finalized    是否<b>本次</b>终结（CAS 命中）；false = 已被别的副本 / 人工终结，或行不存在
     * @param op           本次终结的摘要；未终结时为 null
     * @param counterparty 对侧账；未终结时为 {@link Counterparty#NONE}
     */
    record FinalizeResult(boolean finalized, FinalizedOp op, Counterparty counterparty) {
        public static final FinalizeResult NOT_FINALIZED = new FinalizeResult(false, null, Counterparty.NONE);
    }

    // ================================================================ 清理与回档检查

    /** 清理指标的 {@code table} label（固定集合）。 */
    enum CleanupTable {
        ASSET_OP("guild_asset_op"),
        DAILY_COUNTER("guild_daily_counter"),
        /** 客户端幂等键的去重记录（2026-10-15）。 */
        CLIENT_REQUEST("guild_client_request");

        private final String label;

        CleanupTable(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** 一轮清理删掉的行数。 */
    record CleanupReport(long assetOpsDeleted, long countersDeleted, long clientRequestsDeleted) {
    }

    /**
     * 回档检查的一行摘要（GuildAssetOpBrief，guild_internal.proto:27-37）：stream / kind / status 都是库里的整数原值。
     * status 只会是 APPLIED 或 APPLIED_PARTIAL；updated_ms = 终结时刻。
     */
    record AppliedOpBrief(long opId, long playerId, long guildId, int stream, int kind, int status, long fundsDelta,
                          long contributionDelta, long updatedMs) {
    }

    /**
     * 一页结果。
     *
     * @param nextAfterOpId 下一页游标：还有下一页时 = 本页最后一行的 op_id，否则 0（已查尽）
     */
    record AppliedOpsPage(List<AppliedOpBrief> ops, long nextAfterOpId) {
        public AppliedOpsPage {
            ops = List.copyOf(ops);
        }
    }

    // ================================================================ 提交后的钩子

    /**
     * Store 提交之后要做的事（装配时绑定：失效 → 帮会缓存失效组件；orphan / 清理 → 指标；终结 → 推送）。实现必须便宜、不抛异常
     * （Store 仍会兜住异常只记日志：提交已经发生，不能把一次已生效的终结报成失败）。
     */
    interface Listener {
        /** 终结改过 guild / 成员行：失效 guild(G) 与 p 的映射（op = asset_finalize）。 */
        void invalidate(Invalidation invalidation);

        /** 对侧账无处可记（{@code game_guild_asset_orphans_total{kind,what}}）。 */
        void orphan(Orphan orphan);

        /** 清理删掉的行（{@code game_guild_asset_cleanup_deleted_total{table}}）；每批调用一次，n &gt; 0。 */
        void cleanupDeleted(CleanupTable table, long n);

        /** 本次终结（CAS 命中）并已提交：基线 OnFinalized，origin 决定推不推送。 */
        void finalized(FinalizedOp op);

        Listener NONE = new Listener() {
            @Override
            public void invalidate(Invalidation invalidation) {
            }

            @Override
            public void orphan(Orphan orphan) {
            }

            @Override
            public void cleanupDeleted(CleanupTable table, long n) {
            }

            @Override
            public void finalized(FinalizedOp op) {
            }
        };
    }

    // ================================================================ 方法

    /**
     * 到期行（ListDue，asset_store.go:365-423）：两段非加锁读，只回主键。第一段只取新行（attempts &lt; 3）并占满 limit；只有它不够时才发
     * 第二段取老行、只补缺口（X-03 防饿死：退避封顶的老行永远「早就到期」，一条 SQL 会让它们吃光名额）。两段按主键去重，第一段排前。
     * 总条数 ≤ limit；limit ≤ 0 返回空。
     */
    List<OpKey> listDue(long nowMs, int limit, Deadline deadline);

    /** 按 64 片 HRW 分片拉取到期行（{@code MOD(player_id,64) IN(...)} 放在 LIMIT 之前）。 */
    default List<OpKey> listDue(long nowMs, int limit, Deadline deadline, com.game.common.workshard.WorkShard.SqlFilter filter) {
        if (filter != null && filter.isNone()) {
            return List.of();
        }
        return listDue(nowMs, limit, deadline);
    }

    /**
     * 领取一行（Claim，asset_store.go:425-491）：自动提交的主键 CAS（{@code lease_until_ms < now} 才领）→ 回读整行 → 必须仍是 PENDING 且令牌
     * 是本次的，否则不下发（中间可能被人工终结——对一条已判 ABORTED 的捐献再扣一次 = 丢玩家的钱）→ payload 为空或解不开 → 毒行推迟。
     * CorrelationID = op_id；DeadlineMs / Attempts / LastReason 取库里的值（看得到离帮提前截止）。
     *
     * @param poisonUntilMs 毒行推迟到的绝对时刻（循环按 poison-delay 算好的；Store 不另写毒行延迟常量）
     * @param token         本次领取的令牌（非 0）
     */
    ClaimResult claim(OpKey key, long nowMs, long leaseUntilMs, long poisonUntilMs, long token, Deadline deadline);

    /**
     * 重排：带令牌的 CAS（Reschedule，asset_store.go:520-565；O2 + O14）：attempts + 1、next_attempt_ms、清租约，并写下本次的
     * durable / last_outcome / last_reason。没拿到答复时写什么、部分发放码的粘性，都由循环在传入前定好，这里照写。
     */
    RescheduleResult reschedule(AssetOp op, long nextAttemptMs, AssetOpResult answer, long nowMs, Deadline settle);

    /**
     * 终结（Finalize，asset_store.go:574-591、:657-742）：事务外读不可变列 → 事务内按锁序锁对侧账的行（G / M / Q 守卫）→ O2 点锁 → CAS
     * （{@code status = PENDING}，同写 durable = 1、last_outcome / last_reason、reason_tip_id（只在 REJECTED 时写 scene 原因）、
     * next_attempt_ms = updated_ms = now）→ 影响 1 行才做对侧账。提交后：orphan、未知 kind 日志、失效缓存、{@link Listener#finalized}。
     *
     * @param status 必须是终态，且不能是 ABANDONED（那只由 {@link #abandon} 写）；否则 {@link IllegalArgumentException}，不碰库
     */
    FinalizeResult finalizeOp(OpKey key, AssetOpStatus status, AssetOpResult result, long nowMs, DeliveryOrigin origin,
                              Deadline settle);

    /**
     * 人工终结（ResolveManuallyIfQuiet，asset_store.go）：与 {@link #finalizeOp} 共用同一把 {@code status = PENDING} 的 CAS 与同一份对侧账
     * （人工与循环同时下手只有一个赢家）；写 resolved_by / resolve_reason，同写 next_attempt_ms = now；<b>不置 durable、不改 last_outcome</b>
     * （保留最后一次 scene 真实答复作证据）。碰库之前再校验一次 {@link ManualResolution#validate}（不合法 → {@link IllegalArgumentException}）。
     * 终结回调的 origin 是 {@link DeliveryOrigin#MANUAL}（不推送）。人工入口只有 op_id：先查出它属于哪个玩家，查到两个玩家按故障停下。
     *
     * @param witness 读证据时行上的 {@code lease_until_ms / last_send_ms / attempts}：之后有人领过、发过或重排过这一行就落空，证据作废
     */
    FinalizeResult resolveManuallyIfQuiet(ManualResolution resolution, QuietWitness witness, long nowMs, Deadline deadline);

    // ---- 离线停放与自动放弃（landing-recovery-sync-digest.md §5、§6） ----

    /** 一名玩家的未决行主键，按创建先后，至多 {@code 2 × MAX_PENDING} 条（帮会用两条流）。落地唤醒用。 */
    List<OpKey> listPendingByPlayer(long playerId, Deadline deadline);

    /**
     * 放弃候选：{@code status = PENDING 且 created_ms < createdBeforeMs 且 op_id > afterOpId}，按 op_id 升序。非加锁读、只给候选，
     * 能不能放弃由调用方领到租约之后逐条核对（{@link AssetOpAbandon}）。只列本副本负责的片，与 {@link #listDue} 同一张分工表。
     */
    List<OpKey> listAbandonCandidates(long createdBeforeMs, long afterOpId, int limit, Deadline deadline,
                                      com.game.common.workshard.WorkShard.SqlFilter owned);

    /**
     * 放弃：与 {@link #finalizeOp} 同一个事务骨架与对侧账，CAS 多带租约令牌——判定期间被别的副本接管就落空（它可能已经发出请求）。
     * 不置 durable、不改 last_outcome / last_reason（保留最后一次真实答复作证据）。
     *
     * @param op 本次领到的行（令牌非 0）
     */
    FinalizeResult abandon(AssetOp op, long nowMs, Deadline deadline);

    /**
     * 判定「这一轮不放弃」之后归还租约：只清 lease_until_ms，不动 attempts / next_attempt_ms / last_send_ms。不还的话，下一次领取会把这段租约
     * 折进 last_send_ms，这一行要多等一个安全间隔。
     *
     * @return false = 租约已被接管或行已终结
     */
    boolean releaseLease(AssetOp op, long nowMs, Deadline deadline);

    /** 一条流里同一类未决行的行数与最老一行的 created_ms。 */
    record PendingGroup(int stream, PendingClass pendingClass, long rows, long oldestCreatedMs) {
    }

    /** 未决行按流与「为什么还没终结」归类（O18）；没有行的组合不回。 */
    List<PendingGroup> pendingByClass(Deadline deadline);

    /** 只凭 op_id 读一整行（assetopfix；先查出它属于哪个玩家）；空 = 行不存在。 */
    Optional<GuildAssetOpRow> getOp(long opId, Deadline deadline);

    /** 创建时刻早于 createdBeforeMs 的未决行，按 (created_ms, op_id) 升序，至多 limit 条（O19，assetopfix list）；limit ≤ 0 返回空。 */
    List<GuildAssetOpRow> listStuck(long createdBeforeMs, int limit, Deadline deadline);

    /**
     * 跑一轮清理（CleanupOnce，asset_store.go:1009-1040）：终态行（APPLIED / REJECTED / ABORTED / ABANDONED，next_attempt_ms &lt; now − 保留期；
     * <b>PENDING 与 APPLIED_PARTIAL 永不删</b>）、过期日键计数行、过期周键计数行三类各自分批（每批候选 ≤ 500、批间 100 ms、至多 20 批，
     * 候选不足 500 即停），每行一个 RC 短事务「点锁 → 带复核点删」（1 次尝试、2 s 上限）。计数截止时刻 = now − max(保留期, 8 天)。
     * 客户端幂等键的去重记录（guild_client_request）按 created_ms 与终态行同一个截止删，并排在终态行之前：指令按终结时刻判龄、终结不早于创建，
     * 一笔指令可删时它的去重记录早已可删（批次上限或单行失败仍可能让少量去重记录晚一轮删，那段时间重发同一个键查到记录却查不到指令行——
     * 经济服务按 1005 拒绝、不重新执行）。
     * 删终态行之前先只增推进共享清理水位；推进失败跳过终态行，去重记录与计数行仍独立清理。
     * 一类失败不影响其它类；已删的行数照常经 {@link Listener#cleanupDeleted} 计。线程被中断时停止并报错。
     *
     * @throws IllegalArgumentException 保留期 ≤ 0
     * @throws Deadline.DependencyException 任一类出错（其余类的错误挂在 suppressed 上）
     */
    CleanupReport cleanupOnce(long nowMs, Duration terminalRetention, Duration counterRetention);

    /** 按 64 片 HRW 分片清理终态指令、幂等去重记录与过期计数行（{@code MOD(player_id,64) IN(...)} 放在 LIMIT 之前）。 */
    default CleanupReport cleanupOnce(long nowMs, Duration terminalRetention, Duration counterRetention,
                                      com.game.common.workshard.WorkShard.SqlFilter filter) {
        if (filter != null && filter.isNone()) {
            return new CleanupReport(0, 0, 0);
        }
        return cleanupOnce(nowMs, terminalRetention, counterRetention);
    }

    /** 读已清理终态行的最大截止；未知或故障必须抛异常，回档查询据此拒绝。 */
    default long terminalCleanupWatermark(Deadline deadline) {
        return TerminalCleanupWatermark.UNAVAILABLE.read(deadline);
    }

    /**
     * 回档检查查询（ListAppliedAssetOpsSince，asset_op_divergence_repo.go:105-144）：<b>一条非锁定普通读</b>，不开事务、不加锁、不写索引提示；
     * 按 op_id 升序取 limit + 1 行判断有没有下一页。不另设子预算（调用方在等答复，超时即整次调用失败）；不保证跨页快照一致，
     * 由消费方的写后复查兜底。入参越界（{@link AppliedOpsQuery#invalidReason}）在碰库之前抛 {@link IllegalArgumentException}。
     */
    AppliedOpsPage listAppliedSince(AppliedOpsQuery query, Deadline deadline);
}
