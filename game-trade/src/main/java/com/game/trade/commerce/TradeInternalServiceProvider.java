package com.game.trade.commerce;

import com.game.api.DubboGroups;
import com.game.api.TradeInternalService;
import com.game.common.deadline.Deadline;
import com.game.trade.dispatch.TradeWorkerPool;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import javax.sql.DataSource;
import org.apache.dubbo.config.annotation.DubboService;

/** {@link TradeInternalService} 的 Dubbo 提供方：账号注销删角后的交易收尾清理。收藏不归交易写面管，所以写面没开也要能清。 */
@DubboService(group = DubboGroups.TRADE)
public class TradeInternalServiceProvider implements TradeInternalService {

    /** 一批的期限，短于调用方 3 s 的超时。 */
    private static final long BATCH_BUDGET_MS = 2_500;

    private final CommerceStore store;
    private final TradeWorkerPool workers;

    public TradeInternalServiceProvider(DataSource source, TradeWorkerPool workers) {
        this.store = new CommerceStore(source);
        this.workers = workers;
    }

    /** 清不下去（角色还在、SQL 出错、超时、池满）一律以异常完成：回 false 会被调用方当成「有进展」一直重调。 */
    @Override
    public CompletableFuture<Boolean> purgeRemovedRole(long playerId) {
        Deadline budget = Deadline.after(BATCH_BUDGET_MS);
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return store.transaction(budget, c -> purgeTx(c, playerId));
                } catch (SQLException e) {
                    throw new CompletionException(e);
                }
            }, workers);
        } catch (RejectedExecutionException full) {
            return CompletableFuture.failedFuture(full);
        }
    }

    /**
     * 清一批，回「没有剩」。挂单、合同、资产指令与违约凭证和对手共有，保留；{@code trade_player_op_seq} 只是计数、行永不删除。
     * 信用与评价的写者都先锁角色行、行没了就拒绝，所以清掉之后不会再写回来。
     */
    static boolean purgeTx(Connection c, long playerId) throws SQLException {
        if (!CommerceStore.lockRoles(c, playerId).isEmpty()) {
            throw new IllegalStateException("refusing to purge trade data of a role that still exists, player=" + Long.toUnsignedString(playerId));
        }
        CommerceStore.execute(c, "DELETE FROM trade_favorite WHERE player_id=?", playerId);
        CommerceStore.execute(c, "DELETE FROM trade_seller_credit WHERE seller_player_id=?", playerId);
        return !SellerCreditService.forgetBuyerTx(c, playerId, "");
    }
}
