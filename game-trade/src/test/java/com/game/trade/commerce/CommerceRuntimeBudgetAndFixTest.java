package com.game.trade.commerce;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.trade.store.pb.TradeCommerceRow;
import java.sql.SQLException;
import java.util.ConcurrentModificationException;
import org.junit.jupiter.api.Test;

/** 合同推进的单行预算与失败归因。 */
class CommerceRuntimeBudgetAndFixTest {

    @Test
    void 单行推进预算按预留ACK500ms与推迟300ms且剩余折半封顶5s计算() {
        assertThat(CommerceRuntime.stepBudgetMs(10_000L)).isEqualTo(4_600L);
        assertThat(CommerceRuntime.stepBudgetMs(20_000L)).isEqualTo(5_000L);
        assertThat(CommerceRuntime.stepBudgetMs(1_200L)).isEqualTo(200L);
        assertThat(CommerceRuntime.stepBudgetMs(999L)).isZero();
        assertThat(CommerceRuntime.stepBudgetMs(800L)).isZero();
    }

    @Test
    void 五类失败分类精准区分conflict_roleConflict_ownerChanged_corrupt_backpressure与retry() {
        TradeCommerceRow normal = TradeCommerceRow.newBuilder().setCommerceId(1L).setKind(1).build();
        TradeCommerceRow rmb = TradeCommerceRow.newBuilder().setCommerceId(2L).setKind(6).build();

        assertThat(CommerceRuntime.classifyContractFailure(normal, new ConcurrentModificationException("stale")))
                .isEqualTo("conflict");
        assertThat(CommerceRuntime.classifyContractFailure(normal, new SQLException("serialization", "40001")))
                .as("事务已经自己重做过一遍，还撞就按故障退避").isEqualTo("retry");
        assertThat(CommerceRuntime.classifyContractFailure(normal, new CommerceRules.Refusal(CommerceRules.CONFLICT)))
                .isEqualTo("role_conflict");
        assertThat(CommerceRuntime.classifyContractFailure(normal, new CommerceEngine.OwnerChangedContract("moved")))
                .isEqualTo("owner_changed");
        assertThat(CommerceRuntime.classifyContractFailure(rmb, new CommerceEngine.OwnerChangedContract("moved")))
                .as("寄售牵着商城的订单，不自己隔离，隔几分钟再看").isEqualTo("role_conflict");
        assertThat(CommerceRuntime.classifyContractFailure(normal, new CommerceEngine.CorruptContract("bad")))
                .isEqualTo("corrupt");
        assertThat(CommerceRuntime.classifyContractFailure(normal, new CommerceStore.PendingBackpressure()))
                .isEqualTo("too_many_pending");
        assertThat(CommerceRuntime.classifyContractFailure(normal, new SQLException("io", "08001")))
                .isEqualTo("retry");
    }
}
