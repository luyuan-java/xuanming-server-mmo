package com.game.trade.commerce;

import com.game.discovery.asset.AssetOpWakeSubscriber;
import com.game.discovery.asset.PendingClass;
import java.util.List;

/** 交易后台循环的指标出口，由 {@code TradeMetrics} 实现；缺省什么都不记。实现不得抛异常。 */
public interface CommerceEvents extends AssetOpWakeSubscriber.Observer {

    /** 合同推进失败的类别（{@link CommerceRuntime#classifyContractFailure}）。 */
    List<String> CONTRACT_FAILURES = List.of("retry", "conflict", "role_conflict", "too_many_pending", "owner_changed", "corrupt");
    /** 读写指令行与账本的环节（{@link #opStoreError}）。 */
    List<String> STORE_OPS = List.of("list", "claim", "settle", "ledger", "pending_age", "abandon", "cleanup");
    /** 候选没有放弃的原因（{@link #opAbandonSkipped}）。 */
    List<String> ABANDON_SKIPS = List.of("lease_lost", "not_candidate", "located", "recent", "ledger_error", "ledger_unknown",
        "ledger_seen", "store_error");

    CommerceEvents NONE = new CommerceEvents() {
    };

    /** 一份合同这次没推进成；取值见 {@link #CONTRACT_FAILURES}。 */
    default void contractFailed(String category) {
    }

    /** 一份合同被隔离为人工（数据损坏、归属已变、盘口上的坏对手单）。 */
    default void contractQuarantined() {
    }

    /** 盘口撮合失败；挂单本身没有问题，不推迟它，所以与 {@link #contractFailed} 分开计。 */
    default void matchFailed(String category) {
    }

    /** 这一轮的时间用完了，还有到期的合同没轮到。 */
    default void tickTruncated() {
    }

    /** scene 答了不认识的结局（验签失败、序号滑出窗口等），这条指令要人看。 */
    default void opUnknown(int stream) {
    }

    /** 同一条指令前后两次结局相反，或 scene 的答复与玩家存档相反。 */
    default void opOutcomeFlip(int stream) {
    }

    /** 只到账了一部分，合同已转人工。 */
    default void opPartial(int stream) {
    }

    /** 指令行自身坏了（载荷解不开、流号不认识），没有投递。 */
    default void opPoisoned() {
    }

    /** 读写指令行或账本出错；取值见 {@link #STORE_OPS}。 */
    default void opStoreError(String op) {
    }

    /** 一个流里某一类未决指令的行数与最老一条的年龄；一条都没有就都是 0。 */
    default void pendingOps(int stream, PendingClass pendingClass, long rows, long oldestAgeSeconds) {
    }

    default void opAbandoned(int stream) {
    }

    /** 候选没有放弃；取值见 {@link #ABANDON_SKIPS}。 */
    default void opAbandonSkipped(String reason) {
    }

    default void opsCleaned(int count) {
    }

    @Override
    default void wake(AssetOpWakeSubscriber.Result result) {
    }

    @Override
    default void subscribedShards(int count) {
    }
}
