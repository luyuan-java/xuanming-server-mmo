package com.game.guild.asset;

import com.game.api.asset.AssetRpc;
import com.game.api.proto.AssetOutcome;
import com.game.api.proto.AssetStream;
import com.game.discovery.location.SceneAssetLocator.ResolveResult;
import java.util.List;
import java.util.Locale;

/**
 * 资产通道调用方与重投循环的指标出口（基线 go/shared/assetop/metrics.go 的 {@code assetop_*} 与 scenenode 的 {@code scenenode_resolve_total}；
 * guild-economy-spec §8.2）。实现是 {@code GuildMetrics}（名字带 {@code game_guild_} 前缀）；单测用 {@link #NONE} 或记录器。
 *
 * <p><b>铁律</b>（metrics.go:12-17、AGENTS.md §5）：label 全部来自本接口里的固定枚举，{@code player_id / op_id / seq} 一律不进 label（只进日志）。
 * 流号只分三档（{@link #streamLabel}）：game-guild 只拥有 GUILD_DEBIT / GUILD_CREDIT（不变量 I6），其余（含 0 与越界的坏行）归 {@code other}，
 * 绝不把原始数值放进 label。实现必须便宜、不抛异常、线程安全。
 */
public interface AssetOpMetrics {

    /** 流号 label 的全集（启动时按它预注册）。 */
    List<String> STREAM_LABELS = List.of("guild_debit", "guild_credit", "other");

    /** {@link #pending} 刷新的流（基线 GuildAssetStreams，svc/asset_op.go:78-85）。 */
    List<Integer> GUILD_STREAMS = List.of(AssetStream.ASSET_STREAM_GUILD_DEBIT_VALUE, AssetStream.ASSET_STREAM_GUILD_CREDIT_VALUE);

    /** 一次资产 RPC 的结局 label（{@code rpc_total{outcome}}；scene 的五个结局 + 本端的三个）。 */
    enum RpcOutcome {
        UNKNOWN, APPLIED, REJECTED, RETRY, NOT_HERE,
        /** scene 回了本端不认识的结局值。 */
        OTHER,
        /** 传输层失败（连不上 / 超时 / 过载 / 鉴权失败）。 */
        ERROR,
        /** 没发出去：此刻没有节点持有该玩家（本地合成 NOT_HERE）。 */
        NO_LOCATION;

        public String label() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** scene 结局 → label（outcomeLabel，metrics.go:174-186）。 */
        public static RpcOutcome of(AssetOutcome outcome) {
            if (outcome == null) {
                return OTHER;
            }
            return switch (outcome) {
                case ASSET_OUTCOME_UNKNOWN -> UNKNOWN;
                case ASSET_OUTCOME_APPLIED -> APPLIED;
                case ASSET_OUTCOME_REJECTED -> REJECTED;
                case ASSET_OUTCOME_RETRY -> RETRY;
                case ASSET_OUTCOME_NOT_HERE -> NOT_HERE;
                default -> OTHER;
            };
        }
    }

    /** durable 重查的结果（{@code requery_total{result}}）。 */
    enum RequeryResult {
        /** 等到了落盘。 */
        DURABLE,
        /** 预算用完仍未落盘，或重查拿到非终结结局（换节点 / 账本判坏）。 */
        TIMEOUT,
        /** 重查出错（传输失败）。 */
        ERROR;

        public String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** 领取单行的结果（{@code claim_total{result}}）。 */
    enum ClaimResult {
        CLAIMED, LOST, POISON;

        public String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** 离线读已落盘账本的结果（{@code ledger_read_total{result}}）。 */
    enum LedgerReadResult {
        /** 读到 APPLIED / REJECTED：可终结。 */
        FINALIZED,
        /** 读到了账本，但这个 seq 不是结论（未见 / 旧纪元 / 滑出窗口）：继续等。 */
        UNSEEN,
        /** 没有 player_state 行。 */
        ABSENT,
        /** 读失败 / 超时 / 解析失败 / 账本加载即判损坏。 */
        ERROR;

        public String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** 存储出错的种类（{@code store_errors_total{op}}）。人工终结只在一次性的 CLI 里跑，没有进程可抓，不设指标。 */
    enum StoreOp {
        LIST, CLAIM, DECODE, FINALIZE, RESCHEDULE, LEDGER_READ, PENDING_AGE, WAKE_LIST, ABANDON_LIST, ABANDON, ABANDON_RELEASE,
        /** Java 增项：同步投递的落库执行器满了（行仍 PENDING，租约到期后由循环接手，scene 对同一 seq 只读答复）。 */
        SETTLE_REJECTED,
        /** Java 增项：同步投递的落库在执行器里排队太久、开工时已来不及在请求截止前回包（不落库，行留 PENDING 由循环接手并推送）。 */
        SETTLE_LATE;

        public String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * 一行未决为什么还没终结（{@code pending_rows / pending_oldest_age_seconds{class}}；基线 audit.go ClassifyPending）。
     * 「卡住了」的告警只看 {@link #ONLINE_RETRY}：发给离线玩家的分红、赏金、退款本来就会放很多天，混在一起那条告警永远在响。
     * 基线另有「已够自动放弃的年龄」一类，这里不分：放弃与跳过各有计数，在线玩家身上挂了那么久的行更该算卡住。
     */
    enum PendingClass {
        /** 正常重投：还没投过、没拿到答复，或 scene 让再试。 */
        ONLINE_RETRY,
        /** 最近一次没发出去：玩家不在线，或一时找不到持有他的节点。 */
        OFFLINE,
        /** 投过之后 scene 说不清结局，或流号、载荷解不开：要人看。 */
        ALERT;

        public String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** 自动放弃跳过一行的原因（{@code abandon_skipped_total{reason}}）。 */
    enum AbandonSkip {
        /** 玩家的写权还没释放：有 scene 持有，或持有者死后还没人代为释放。 */
        LOCATED,
        /** 距最后一次可能的发送不足安全间隔。 */
        RECENT,
        /** 已落盘账本里已有结局：按已见结局正常终结。 */
        LEDGER_SEEN,
        /** 读写权与账本失败。 */
        LEDGER_ERROR,
        /** 账本给不出「确定未见」：没有玩家行或状态行、纪元过期、滑出窗口、跳号、损坏。 */
        LEDGER_UNKNOWN,
        /** 没领到租约，或提交时令牌已对不上。 */
        LEASE_LOST,
        /** 提交时存储出错。 */
        STORE_ERROR,
        /** 领到之后复核，发现它不是候选：不够老、流号非法，或行上缺建行 / 发送时刻。 */
        NOT_CANDIDATE;

        public String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** 流号 → label：1 guild_debit、2 guild_credit、其余 other。 */
    static String streamLabel(int stream) {
        return switch (stream) {
            case AssetStream.ASSET_STREAM_GUILD_DEBIT_VALUE -> STREAM_LABELS.get(0);
            case AssetStream.ASSET_STREAM_GUILD_CREDIT_VALUE -> STREAM_LABELS.get(1);
            default -> STREAM_LABELS.get(2);
        };
    }

    // ---------------------------------------------------------------- 调用方（caller.go）

    /** 一次实际发出的资产 RPC（{@code rpc_total} + {@code rpc_duration}）。 */
    void rpc(int stream, AssetRpc rpc, RpcOutcome outcome, long elapsedNanos);

    /** 没发出去（{@code rpc_total{outcome="no_location"}}，不进耗时）。 */
    void noLocation(int stream, AssetRpc rpc);

    void requery(AssetRpc rpc, RequeryResult result);

    /** 同一 seq 两次查询给出不同终结结局（违反 I2，必须告警）。 */
    void outcomeFlip(int stream);

    /** 部分发放（对侧账不做，须人工补偿）。 */
    void partial(int stream);

    /** 一次定位的结局（{@code game_guild_scene_resolve_total{result}}）。 */
    void resolved(ResolveResult result);

    // ---------------------------------------------------------------- 循环（reconcile.go）

    void finalized(int stream, AssetOpStatus status);

    void rescheduled(int stream, AssetOpAction reason);

    /** 重排落空：租约已被别的副本接管，本次结果被丢弃。 */
    void rescheduleLost(int stream);

    /** scene 回 UNKNOWN / 坏流号 / 终结分支算不出状态（必须告警）。 */
    void unknown(int stream);

    void claim(ClaimResult result);

    void ledgerRead(LedgerReadResult result);

    void storeError(StoreOp op);

    /** 某条流里某一类未决行的行数与最老一行的年龄（秒）；没有时都是 0。 */
    void pending(int stream, PendingClass pendingClass, long rows, double oldestAgeSeconds);

    // ---------------------------------------------------------------- 自动放弃（abandon.go）

    default void abandoned(int stream) {
    }

    default void abandonSkipped(AbandonSkip reason) {
    }

    /** 不接指标（单测、CLI）。 */
    AssetOpMetrics NONE = new AssetOpMetrics() {
        @Override
        public void rpc(int stream, AssetRpc rpc, RpcOutcome outcome, long elapsedNanos) {
        }

        @Override
        public void noLocation(int stream, AssetRpc rpc) {
        }

        @Override
        public void requery(AssetRpc rpc, RequeryResult result) {
        }

        @Override
        public void outcomeFlip(int stream) {
        }

        @Override
        public void partial(int stream) {
        }

        @Override
        public void resolved(ResolveResult result) {
        }

        @Override
        public void finalized(int stream, AssetOpStatus status) {
        }

        @Override
        public void rescheduled(int stream, AssetOpAction reason) {
        }

        @Override
        public void rescheduleLost(int stream) {
        }

        @Override
        public void unknown(int stream) {
        }

        @Override
        public void claim(ClaimResult result) {
        }

        @Override
        public void ledgerRead(LedgerReadResult result) {
        }

        @Override
        public void storeError(StoreOp op) {
        }

        @Override
        public void pending(int stream, PendingClass pendingClass, long rows, double oldestAgeSeconds) {
        }
    };
}
