package com.game.mall;

import java.util.List;

/** 内部游戏交付与退款待办契约；付款事实仍只来自渠道认证面，资产证明仅由 trade 提交。 */
public final class DeliveryApi {
    private DeliveryApi() {}

    public record Poll(int limit, String cursor) {
        public Poll(int limit) { this(limit, ""); }
    }

    /**
     * 发放物二选一：物品（itemConfigId × itemCount）或货币（currencyType × currencyAmount），都已乘过购买数量，另一种全为 0。
     * 货币种类 0 是银两，有没有货币发放看 currencyAmount 是否大于 0。
     */
    public record Intent(String orderId, String buyerId, String buyerAccount, String buyerOwnerRevision,
                         long skuId, int quantity, int itemConfigId, int itemCount,
                         String title, long amountMinor, String currency, int currencyType, long currencyAmount) {}

    /**
     * 页游标属于扫描包装，不进入原 Intent 或游戏合同摘要。
     * paymentRevision 同理放包装里：订单绑定付款的最新修订号（有扣回待办时，见 ReversalEntry），没有为 0；
     * 奇数 = 付款已被撤销，trade 不再发放，只记作废标记并回执 VOIDED。
     */
    public record Entry(Intent intent, String cursor, int paymentRevision) {
        public Entry(Intent intent, String cursor) { this(intent, cursor, 0); }
    }

    public record PollPage(List<Entry> entries) {}

    /** 退款待办分页请求（/internal/refunds/poll，payment 角色）。 */
    public record RefundPoll(int limit, String cursor) {
        public RefundPoll() { this(100, ""); }
        public RefundPoll(String cursor) { this(100, cursor == null ? "" : cursor); }
    }

    public record RefundPage(List<MallApi.PendingRefund> entries, String nextCursor) {}

    public record OrderPage(String afterOrderId, int limit, String buyerAccount, String buyerOwnerRevision) {}

    public record SkuPage(long afterSkuId, int limit) {}

    public record Receipt(String orderId, String tradeOrderId, String state, String proof) {}

    // 发放物二选一：物品（itemConfigId × countPerUnit）或货币（currencyType × currencyAmount），都是每份数量，另一种全为 0。
    // 玩家看到的商品名由客户端按这几个编号拼；title 只是后台备注名（渠道收银台的商品描述可用），trade 不往玩家下发。
    public record Sku(long skuId, String title, long priceMinor, String currency, long available,
        int itemConfigId, int countPerUnit, int currencyType, long currencyAmount) {}

    public record Skus(List<Sku> skus) {}

    /** 扣回待办（/internal/reversals/poll，delivery 角色）：渠道撤销或恢复付款后，由 trade 把发放收敛到最新修订号。 */
    public record ReversalEntry(Intent intent, int revision, boolean entitled, String cursor) {}

    public record ReversalPage(List<ReversalEntry> entries) {}

    /**
     * 扣回回执（/internal/reversals/receipt，delivery 角色）：state 取 REVERSED（已不持有）/ DELIVERED（持有）/
     * REFUND_PENDING（撤销被撤回而 trade 判定不再补发，退款）/ MANUAL（扣不回，人工）。
     */
    public record ReversalReceipt(String orderId, int revision, String tradeOrderId, String state, String proof) {}
}
