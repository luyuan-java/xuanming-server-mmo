package com.game.mall;

import com.game.common.RunMode;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Mall 侧可靠交付意图与退款/转人工待办；相同 order 只能绑定一个 trade 合同，未知结果保留原意图。 */
@Component
public final class DeliveryStore {
    /** 一单货币发放的上限，与商城金额上限同一量级；上架（CatalogAdminStore）与下单冻结（MallOrderStore.create）按同一个值拦。 */
    static final long MAX_CURRENCY_GRANT = 9_000_000_000_000_000L;
    /**
     * 交付待办与扣回待办共用的订单条款列（Intent 的来源）。同一张订单走这两条路给 trade 的 Intent 必须逐字段相同：
     * trade 按 Intent 的摘要找回同一张合同（OfficialMallClient）。调用方以别名 d 引入交付待办。
     */
    private static final String INTENT_COLUMNS = "d.order_sn,d.buyer_id,d.sku_id,d.quantity,g.item_config_id,g.count_per_unit,g.title,"
            + "o.pay_amount,o.currency,p.buyer_account,p.buyer_owner_revision,o.buyer_id,o.sku_id,o.quantity,g.currency_type,g.currency_amount";
    private static final String INTENT_JOINS = "JOIN commerce_order_grant g ON g.order_sn=d.order_sn JOIN oms_order o ON o.order_sn=d.order_sn "
            + "LEFT JOIN commerce_official_owner p ON p.order_sn=d.order_sn";
    /** INTENT_COLUMNS 之后的第一列。 */
    private static final int AFTER_INTENT = 17;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final PaymentPolicy paymentPolicy;
    private final RmbConsignmentStore consignments;
    private final Clock clock;

    public DeliveryStore(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this(jdbc, manager, null, RunMode.PROD);
    }

    public DeliveryStore(JdbcTemplate jdbc, PlatformTransactionManager manager, MallProperties properties) {
        this(jdbc, manager, properties, RunMode.PROD);
    }

    public DeliveryStore(JdbcTemplate jdbc, PlatformTransactionManager manager, MallProperties properties,
                         @Value("${game.run-mode:prod}") String runMode) {
        this(jdbc, manager, properties, RunMode.parse(runMode));
    }

    DeliveryStore(JdbcTemplate jdbc, PlatformTransactionManager manager, MallProperties properties, RunMode runMode) {
        this(jdbc, manager, properties, runMode, new RmbConsignmentStore(jdbc, manager, Clock.systemUTC(),
                new RmbConsignmentProperties(), (RmbConsignmentStore.PayoutEvidenceVerifier) null));
    }

    @Autowired
    public DeliveryStore(JdbcTemplate jdbc, PlatformTransactionManager manager, MallProperties properties,
                         @Value("${game.run-mode:prod}") String runMode, RmbConsignmentStore consignments) {
        this(jdbc, manager, properties, RunMode.parse(runMode), consignments);
    }

    DeliveryStore(JdbcTemplate jdbc, PlatformTransactionManager manager, MallProperties properties, RunMode runMode,
                  RmbConsignmentStore consignments) {
        this.jdbc = jdbc;
        this.consignments = consignments;
        this.clock = Clock.systemUTC();
        this.paymentPolicy = new PaymentPolicy(jdbc, properties, runMode);
        this.tx = new TransactionTemplate(manager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.tx.setTimeout(5);
    }

    public DeliveryApi.Skus skus() {
        return skus(new DeliveryApi.SkuPage(0, 100));
    }

    public DeliveryApi.Skus skus(DeliveryApi.SkuPage page) {
        if (page == null || page.afterSkuId() < 0 || page.limit() < 1 || page.limit() > 100) {
            throw new MallException(400, "商品分页非法");
        }
        return new DeliveryApi.Skus(jdbc.query("SELECT s.id,g.title,s.price_minor,s.currency,s.stock-s.lock_stock,"
                        + "g.item_config_id,g.count_per_unit,g.currency_type,g.currency_amount FROM "
                        + "pms_sku_stock s JOIN commerce_sku_grant g ON g.sku_id=s.id WHERE "
                        + "s.published=1 AND s.stock>s.lock_stock AND s.id>? ORDER BY s.id LIMIT ?",
                (r, n) -> new DeliveryApi.Sku(r.getLong(1), r.getString(2), r.getLong(3), r.getString(4), r.getLong(5),
                        r.getInt(6), r.getInt(7), r.getInt(8), r.getLong(9)),
                page.afterSkuId(), page.limit()));
    }

    public List<DeliveryApi.Intent> poll(int limit) {
        return poll(new DeliveryApi.Poll(limit)).entries().stream().map(DeliveryApi.Entry::intent).toList();
    }

    private record PendingRow(DeliveryApi.Intent intent, int paymentRevision) {}

    /**
     * 待办页（交付、扣回、寄售交付）按订单号升序翻：游标是上一次实际处理到的订单号，空串从头开始，一轮的最后一项返回空串、下轮从头再来。
     * 订单号是随机 UUID，新单均匀插在整段里而不是一直添在末尾，所以不用另记本轮上界，一轮也总能走完。
     */
    static String afterOrder(DeliveryApi.Poll input) {
        String cursor = input.cursor() == null ? "" : input.cursor();
        if (!cursor.isEmpty() && !cursor.matches(PaymentPolicy.ORDER)) {
            throw new MallException(400, "invalid pending cursor");
        }
        return cursor;
    }

    /**
     * 交付待办。订单有扣回待办时照样下发，并带上绑定付款的最新修订号：付款在交付之前就被撤销的订单，trade 见到奇数修订号只记
     * 作废标记并回执 VOIDED，交付待办由此了结；不会因为交付待办先于扣回待办被看到而把已撤销的订单先发出去再扣回来。
     */
    public DeliveryApi.PollPage poll(DeliveryApi.Poll input) {
        if (input == null || input.limit() < 1 || input.limit() > 100) {
            throw new MallException(400, "交付批量非法");
        }
        var rows = jdbc.query("SELECT " + INTENT_COLUMNS + ",COALESCE(v.revision,0) FROM commerce_delivery_intent d " + INTENT_JOINS
                        + " LEFT JOIN commerce_reversal_intent v ON v.order_sn=d.order_sn"
                        + " WHERE d.status='PENDING' AND d.sku_id<>0 AND d.order_sn>? ORDER BY d.order_sn LIMIT ?",
                (r, n) -> new PendingRow(intent(r), r.getInt(AFTER_INTENT)), afterOrder(input), input.limit() + 1);
        boolean hasMore = rows.size() > input.limit();
        int count = Math.min(rows.size(), input.limit());
        List<DeliveryApi.Entry> entries = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            var row = rows.get(i);
            entries.add(new DeliveryApi.Entry(row.intent(), !hasMore && i == count - 1 ? "" : row.intent().orderId(),
                    row.paymentRevision()));
        }
        return new DeliveryApi.PollPage(List.copyOf(entries));
    }

    /**
     * 一行订单条款（INTENT_COLUMNS）转成 Intent。发放物二选一：物品（itemConfigId × itemCount，已乘购买数量，一单至多 4096 件）
     * 或货币（currencyType × currencyAmount，已乘购买数量），另一种全为 0。货币种类 0 是银两，有没有货币发放看数量是否大于 0。
     * 冻结的条款越界或两种都有说明存储已坏，回 503。
     */
    private static DeliveryApi.Intent intent(ResultSet r) throws SQLException {
        if (!r.getString(2).equals(r.getString(12)) || r.getLong(3) != r.getLong(13) || r.getInt(4) != r.getInt(14)) {
            throw new MallException(503, "交付意图与原OMS角色或商品不符");
        }
        int quantity = r.getInt(4), itemConfigId = r.getInt(5), perUnit = r.getInt(6), currencyType = r.getInt(15);
        long currencyPerUnit = r.getLong(16);
        int itemCount = 0;
        long currencyAmount = 0;
        try {
            if (itemConfigId > 0 && perUnit > 0 && currencyType == 0 && currencyPerUnit == 0) {
                long count = Math.multiplyExact(quantity, (long) perUnit);
                if (count < 1 || count > 4096) {
                    throw new MallException(503, "已冻结的SKU游戏数量越界");
                }
                itemCount = (int) count;
            } else if (itemConfigId == 0 && perUnit == 0 && CatalogAdminStore.ALLOWED_CURRENCY_TYPES.contains(currencyType)
                    && currencyPerUnit > 0 && quantity > 0) {
                currencyAmount = Math.multiplyExact(quantity, currencyPerUnit);
                if (currencyAmount > MAX_CURRENCY_GRANT) {
                    throw new MallException(503, "frozen SKU currency amount is out of range");
                }
            } else {
                throw new MallException(503, "frozen SKU grant is invalid");
            }
        } catch (ArithmeticException overflow) {
            throw new MallException(503, "frozen SKU grant amount overflows");
        }
        return new DeliveryApi.Intent(r.getString(1), r.getString(2),
                CommerceIdentity.storedAccount(r.getBytes(10)), CommerceIdentity.storedRevision(r.getBytes(11)),
                r.getLong(3), quantity, itemConfigId, itemCount, r.getString(7), r.getLong(8), r.getString(9), currencyType, currencyAmount);
    }

    public void receipt(DeliveryApi.Receipt in) {
        if (in == null || in.orderId() == null || !in.orderId().matches("[0-9a-f-]{36}") || in.tradeOrderId() == null
                || !in.tradeOrderId().matches("[1-9][0-9]{0,19}") || in.proof() == null
                || !in.proof().matches("[0-9a-f]{64}")
                || !Set.of("DELIVERED", "REFUND_PENDING", "MANUAL", "VOIDED").contains(in.state())) {
            throw new MallException(400, "交付持久回执非法");
        }
        tx.executeWithoutResult(status -> {
            var orders = jdbc.queryForList("SELECT status,sku_id FROM oms_order WHERE order_sn=? FOR UPDATE", in.orderId());
            var rows = jdbc.queryForList("SELECT status FROM commerce_delivery_intent WHERE order_sn=? FOR UPDATE", in.orderId());
            if (rows.size() != 1) {
                throw new MallException(404, "交付意图不存在");
            }
            var existing = jdbc.queryForList("SELECT trade_order_id,state,proof FROM commerce_delivery_receipt WHERE order_sn=?", in.orderId());
            if (!existing.isEmpty()) {
                var old = existing.getFirst();
                if (!in.tradeOrderId().equals(old.get("trade_order_id")) || !in.state().equals(old.get("state"))) {
                    throw new MallException(409, "同一交付意图的终局发生冲突");
                }
                return;
            }
            if (!"PENDING".equals(rows.getFirst().get("status"))) {
                throw new MallException(409, "交付意图已终结但缺原始回执");
            }
            if (orders.size() != 1) {
                throw new MallException(409, "交付订单不在已支付待交付状态");
            }
            boolean reversalOwned = !jdbc.queryForList(
                    "SELECT revision FROM commerce_reversal_intent WHERE order_sn=? FOR UPDATE", in.orderId()).isEmpty();
            if (!reversalOwned && (((Number) orders.getFirst().get("status")).intValue() != 1 || "VOIDED".equals(in.state()))) {
                throw new MallException(409, "交付订单不在已支付待交付状态");
            }
            if (((Number) orders.getFirst().get("sku_id")).longValue() == 0) {
                if (consignments.mapping(in.orderId()) == null) {
                    throw new MallException(503, "寄售交付原身份缺失");
                }
            } else {
                var original = jdbc.query("SELECT buyer_account,buyer_owner_revision FROM commerce_official_owner WHERE order_sn=?",
                        (row, index) -> List.of(CommerceIdentity.storedAccount(row.getBytes(1)), CommerceIdentity.storedRevision(row.getBytes(2))),
                        in.orderId());
                if (original.size() != 1) {
                    throw new MallException(503, "官方交付原身份缺失");
                }
            }
            consignments.delivered(in.orderId(), in.state());
            jdbc.update("INSERT INTO commerce_delivery_receipt(order_sn,trade_order_id,state,proof) VALUES(?,?,?,?)",
                    in.orderId(), in.tradeOrderId(), in.state(), in.proof());
            jdbc.update("UPDATE commerce_delivery_intent SET status=? WHERE order_sn=? AND status='PENDING'",
                    in.state(), in.orderId());
            if (reversalOwned) {
                return;
            }
            if (in.state().equals("DELIVERED")) {
                jdbc.update("UPDATE oms_order SET status=2 WHERE order_sn=? AND status=1", in.orderId());
            }
            if (in.state().equals("MANUAL")) {
                jdbc.update("UPDATE oms_order SET status=7 WHERE order_sn=? AND status=1", in.orderId());
            }
            if (in.state().equals("REFUND_PENDING")) {
                insertDeliveryRejectedRefund(in.orderId(), "交付退款缺订单付款回执");
                jdbc.update("UPDATE oms_order SET status=5 WHERE order_sn=? AND status=1", in.orderId());
            }
        });
    }

    public List<MallApi.PendingRefund> refunds() {
        return refundsPage(new DeliveryApi.RefundPoll(100, "")).entries();
    }

    /** 按确定性游标分页列出待退款的付款（/internal/refunds/poll，payment 角色）。 */
    public DeliveryApi.RefundPage refundsPage(DeliveryApi.RefundPoll input) {
        int limit = input == null || input.limit() == 0 ? 100 : input.limit();
        if (limit < 1 || limit > 100) {
            throw new MallException(400, "退款分页批量非法");
        }
        String rawCursor = input == null || input.cursor() == null ? "" : input.cursor();
        List<MallApi.PendingRefund> rows;
        if (rawCursor.isEmpty()) {
            rows = jdbc.query("SELECT r.order_sn,p.channel,p.transaction_id,p.amount_minor,p.currency,r.source FROM "
                            + "commerce_refund_intent r JOIN commerce_payment_receipt p ON p.channel=r.channel AND p.transaction_id=r.transaction_id "
                            + "WHERE r.status='PENDING' ORDER BY r.order_sn,r.channel,r.transaction_id LIMIT ?",
                    (r, n) -> new MallApi.PendingRefund(r.getString(1), r.getString(2), r.getString(3),
                            r.getLong(4), r.getString(5), MallApi.RefundReason.stored(r.getString(6))),
                    limit + 1);
        } else {
            String[] parts = rawCursor.split(":", -1);
            if (parts.length != 4 || !"r1".equals(parts[0])
                    || !parts[1].matches(PaymentPolicy.ORDER)
                    || !parts[2].matches("[a-z][a-z0-9_-]{1,31}")
                    || !parts[3].matches("[A-Za-z0-9_-]{1,128}")) {
                throw new MallException(400, "退款分页游标非法");
            }
            byte[] channelBytes = ascii(parts[2]);
            byte[] txnBytes = ascii(parts[3]);
            rows = jdbc.query("SELECT r.order_sn,p.channel,p.transaction_id,p.amount_minor,p.currency,r.source FROM "
                            + "commerce_refund_intent r JOIN commerce_payment_receipt p ON p.channel=r.channel AND p.transaction_id=r.transaction_id "
                            + "WHERE r.status='PENDING' AND (r.order_sn>? OR (r.order_sn=? AND (r.channel>? OR (r.channel=? AND r.transaction_id>?)))) "
                            + "ORDER BY r.order_sn,r.channel,r.transaction_id LIMIT ?",
                    (r, n) -> new MallApi.PendingRefund(r.getString(1), r.getString(2), r.getString(3),
                            r.getLong(4), r.getString(5), MallApi.RefundReason.stored(r.getString(6))),
                    parts[1], parts[1], channelBytes, channelBytes, txnBytes, limit + 1);
        }
        boolean hasMore = rows.size() > limit;
        List<MallApi.PendingRefund> entries = hasMore ? List.copyOf(rows.subList(0, limit)) : List.copyOf(rows);
        String nextCursor = "";
        if (hasMore && !entries.isEmpty()) {
            var last = entries.getLast();
            nextCursor = "r1:" + last.orderId() + ":" + last.channel() + ":" + last.transactionId();
        }
        return new DeliveryApi.RefundPage(entries, nextCursor);
    }

    /** 渠道报告某一笔付款已退款（按 channel + paymentTransactionId 幂等）。 */
    public void refunded(MallApi.Refund in) {
        if (in == null || in.orderId() == null || !in.orderId().matches(PaymentPolicy.ORDER)
                || in.channel() == null || !in.channel().matches("[a-z][a-z0-9_-]{1,31}")
                || in.paymentTransactionId() == null || !in.paymentTransactionId().matches("[A-Za-z0-9_-]{1,128}")
                || in.transactionId() == null || !in.transactionId().matches("[A-Za-z0-9_-]{1,128}")) {
            throw new MallException(400, "退款回执非法");
        }
        try {
            settleRefund(in);
        } catch (DuplicateKeyException reused) {
            throw new MallException(409, "退款流水已用于其他付款");
        }
    }

    private void settleRefund(MallApi.Refund in) {
        tx.executeWithoutResult(status -> {
            var lockedOrder = jdbc.queryForList("SELECT status FROM oms_order WHERE order_sn=? FOR UPDATE", in.orderId());
            if (lockedOrder.size() != 1) {
                throw new MallException(404, "退款订单不存在");
            }
            var intents = jdbc.queryForList("SELECT order_sn,source,status FROM commerce_refund_intent "
                    + "WHERE channel=? AND transaction_id=? FOR UPDATE", ascii(in.channel()), ascii(in.paymentTransactionId()));
            if (intents.size() != 1 || !in.orderId().equals(intents.getFirst().get("order_sn"))) {
                throw new MallException(404, "退款待办不存在");
            }
            var intent = intents.getFirst();
            var original = jdbc.queryForList("SELECT order_sn,amount_minor,currency FROM commerce_payment_receipt "
                    + "WHERE channel=? AND transaction_id=?", ascii(in.channel()), ascii(in.paymentTransactionId()));
            if (original.size() != 1) {
                throw new MallException(503, "退款待办缺原付款回执");
            }
            var row = original.getFirst();
            if (((Number) row.get("amount_minor")).longValue() != in.amountMinor()
                    || !row.get("currency").equals(in.currency())) {
                throw new MallException(409, "退款金额币种不符");
            }
            boolean ordersOwnPayment = MallApi.RefundReason.stored((String) intent.get("source")).refundsOrdersOwnPayment();
            if (ordersOwnPayment != in.orderId().equals(row.get("order_sn"))) {
                throw new MallException(503, "退款待办来源与付款绑定不一致");
            }
            paymentPolicy.refund(in);
            var prior = jdbc.queryForList("SELECT transaction_id FROM commerce_refund_receipt "
                    + "WHERE channel=? AND payment_transaction_id=?", String.class, ascii(in.channel()), ascii(in.paymentTransactionId()));
            if (!prior.isEmpty()) {
                if (!in.transactionId().equals(prior.getFirst())) {
                    throw new MallException(409, "退款流水冲突");
                }
                return;
            }
            String intentStatus = (String) intent.get("status");
            if ("MANUAL".equals(intentStatus) || "REVOKED".equals(intentStatus)) {
                throw new MallException(409, "退款待办已终结");
            }
            if (!"PENDING".equals(intentStatus)) {
                throw new MallException(503, "退款待办已终结但缺退款回执");
            }
            if (ordersOwnPayment && ((Number) lockedOrder.getFirst().get("status")).intValue() != 5) {
                throw new MallException(409, "订单不在退款中");
            }
            jdbc.update("INSERT INTO commerce_refund_receipt(channel,payment_transaction_id,transaction_id,order_sn,amount_minor,currency) "
                            + "VALUES(?,?,?,?,?,?)",
                    ascii(in.channel()), ascii(in.paymentTransactionId()), ascii(in.transactionId()), in.orderId(),
                    in.amountMinor(), in.currency());
            if (jdbc.update("UPDATE commerce_refund_intent SET status='REFUNDED' WHERE channel=? AND transaction_id=? AND status='PENDING'",
                    ascii(in.channel()), ascii(in.paymentTransactionId())) != 1) {
                throw new MallException(409, "退款待办状态冲突");
            }
            if (ordersOwnPayment && jdbc.update("UPDATE oms_order SET status=6 WHERE order_sn=? AND status=5", in.orderId()) != 1) {
                throw new MallException(409, "订单状态冲突");
            }
        });
    }

    /** 退款转人工（/internal/refunds/close，payment 角色）。 */
    public void closeRefund(MallApi.RefundClosure in) {
        if (in == null || in.orderId() == null || !in.orderId().matches(PaymentPolicy.ORDER)
                || in.channel() == null || !in.channel().matches("[a-z][a-z0-9_-]{1,31}")
                || in.paymentTransactionId() == null || !in.paymentTransactionId().matches("[A-Za-z0-9_-]{1,128}")
                || in.reason() == null || !in.reason().matches("[A-Za-z0-9_.:-]{1,64}")) {
            throw new MallException(400, "退款转人工参数非法");
        }
        paymentPolicy.requireChannel(in.channel());
        tx.executeWithoutResult(status -> {
            var lockedOrder = jdbc.queryForList("SELECT status FROM oms_order WHERE order_sn=? FOR UPDATE", in.orderId());
            if (lockedOrder.size() != 1) {
                throw new MallException(404, "退款订单不存在");
            }
            var intents = jdbc.queryForList("SELECT order_sn,source,status FROM commerce_refund_intent "
                    + "WHERE channel=? AND transaction_id=? FOR UPDATE", ascii(in.channel()), ascii(in.paymentTransactionId()));
            if (intents.size() != 1 || !in.orderId().equals(intents.getFirst().get("order_sn"))) {
                throw new MallException(404, "退款待办不存在");
            }
            String current = (String) intents.getFirst().get("status");
            if ("MANUAL".equals(current)) {
                return;
            }
            if (!"PENDING".equals(current)) {
                throw new MallException(409, "退款待办已终结");
            }
            jdbc.update("UPDATE commerce_refund_intent SET status='MANUAL',close_reason=? WHERE channel=? AND transaction_id=? AND status='PENDING'",
                    in.reason(), ascii(in.channel()), ascii(in.paymentTransactionId()));
            boolean ordersOwnPayment = MallApi.RefundReason.stored((String) intents.getFirst().get("source")).refundsOrdersOwnPayment();
            if (ordersOwnPayment && jdbc.update("UPDATE oms_order SET status=7 WHERE order_sn=? AND status=5", in.orderId()) != 1) {
                throw new MallException(503, "订单本身的退款待办与订单状态不一致");
            }
        });
    }

    /**
     * 扣回待办（/internal/reversals/poll，delivery 角色）：渠道撤销或撤销又被撤回绑定付款后，
     * 通知 trade 将该订单的发放收敛到最新修订号（偶数 = 应持有，奇数 = 应扣回）。
     */
    public DeliveryApi.ReversalPage reversals(DeliveryApi.Poll input) {
        if (input == null || input.limit() < 1 || input.limit() > 100) {
            throw new MallException(400, "扣回批量非法");
        }
        record ReversalRow(DeliveryApi.Intent intent, int revision) {}
        var rows = jdbc.query("SELECT " + INTENT_COLUMNS + ",v.revision FROM commerce_reversal_intent v "
                        + "JOIN commerce_delivery_intent d ON d.order_sn=v.order_sn " + INTENT_JOINS
                        + " WHERE v.status='PENDING' AND d.sku_id<>0 AND v.order_sn>? ORDER BY v.order_sn LIMIT ?",
                (r, n) -> {
                    int revision = r.getInt(AFTER_INTENT);
                    if (revision < 1) {
                        throw new MallException(503, "扣回待办修订号非法");
                    }
                    return new ReversalRow(intent(r), revision);
                },
                afterOrder(input), input.limit() + 1);
        boolean hasMore = rows.size() > input.limit();
        int count = Math.min(rows.size(), input.limit());
        List<DeliveryApi.ReversalEntry> entries = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            var row = rows.get(i);
            entries.add(new DeliveryApi.ReversalEntry(row.intent(), row.revision(), row.revision() % 2 == 0,
                    !hasMore && i == count - 1 ? "" : row.intent().orderId()));
        }
        return new DeliveryApi.ReversalPage(List.copyOf(entries));
    }

    /**
     * 扣回回执（/internal/reversals/receipt，delivery 角色）：按 (order_sn, revision) 幂等，同一修订号换一种结论回 409；
     * 仅最新修订号推进待办与订单（REVERSED -> 9、DELIVERED -> 2、MANUAL -> 7、REFUND_PENDING -> 5），旧修订号只留档。
     * 结论必须与修订号相符：撤销（奇数）只能 REVERSED / MANUAL，恢复（偶数）只能 DELIVERED / REFUND_PENDING / MANUAL。
     * <p>REFUND_PENDING：撤销被撤回、付款又有效，而 trade 补不了发放（补发被拒、买家角色已换主），判定这一单不交付。
     * 与交付被拒同一种退款：同一事务按订单绑定的那笔付款建退款待办（jubaozhai-market.md §15.7.4）。之后渠道再修订这笔付款，
     * PaymentRevisionStore 按退款待办处理，不再写扣回待办。
     */
    public void reversalReceipt(DeliveryApi.ReversalReceipt in) {
        if (in == null || in.orderId() == null || !in.orderId().matches(PaymentPolicy.ORDER) || in.revision() < 1
                || in.tradeOrderId() == null || !in.tradeOrderId().matches("[1-9][0-9]{0,19}")
                || in.proof() == null || !in.proof().matches("[0-9a-f]{64}")
                || !Set.of("REVERSED", "DELIVERED", "REFUND_PENDING", "MANUAL").contains(in.state())) {
            throw new MallException(400, "扣回回执非法");
        }
        boolean entitled = in.revision() % 2 == 0;
        if (!(entitled ? Set.of("DELIVERED", "REFUND_PENDING", "MANUAL") : Set.of("REVERSED", "MANUAL")).contains(in.state())) {
            throw new MallException(400, "扣回回执的结论与修订号不符");
        }
        tx.executeWithoutResult(status -> {
            var orders = jdbc.queryForList("SELECT status FROM oms_order WHERE order_sn=? FOR UPDATE", in.orderId());
            if (orders.size() != 1) {
                throw new MallException(404, "扣回订单不存在");
            }
            var intents = jdbc.queryForList("SELECT revision,status FROM commerce_reversal_intent WHERE order_sn=? FOR UPDATE", in.orderId());
            if (intents.size() != 1) {
                throw new MallException(404, "扣回待办不存在");
            }
            int latest = ((Number) intents.getFirst().get("revision")).intValue();
            if (in.revision() > latest) {
                throw new MallException(409, "扣回回执的修订号超过商城记下的最新修订号");
            }
            var existing = jdbc.queryForList("SELECT trade_order_id,state,proof FROM commerce_reversal_receipt WHERE order_sn=? AND revision=?",
                    in.orderId(), in.revision());
            if (!existing.isEmpty()) {
                var old = existing.getFirst();
                if (!in.tradeOrderId().equals(old.get("trade_order_id")) || !in.state().equals(old.get("state"))) {
                    throw new MallException(409, "同一修订号的扣回结论发生冲突");
                }
                return;
            }
            jdbc.update("INSERT INTO commerce_reversal_receipt(order_sn,revision,trade_order_id,state,proof) VALUES(?,?,?,?,?)",
                    in.orderId(), in.revision(), in.tradeOrderId(), in.state(), in.proof());
            if (in.revision() < latest) {
                return;
            }
            if (!"PENDING".equals(intents.getFirst().get("status"))) {
                throw new MallException(503, "扣回待办已终结但缺这个修订号的回执");
            }
            jdbc.update("UPDATE commerce_reversal_intent SET status=?,updated_ms=? WHERE order_sn=? AND revision=? AND status='PENDING'",
                    in.state(), clock.millis(), in.orderId(), in.revision());
            if (in.state().equals("REFUND_PENDING")) {
                insertDeliveryRejectedRefund(in.orderId(), "payment receipt is missing for the reversal refund");
            }
            int next = switch (in.state()) {
                case "REVERSED" -> 9;
                case "DELIVERED" -> 2;
                case "REFUND_PENDING" -> 5;
                default -> 7;
            };
            if (jdbc.update("UPDATE oms_order SET status=? WHERE order_sn=? AND status=8", next, in.orderId()) != 1) {
                throw new MallException(503, "扣回中的订单状态不一致");
            }
        });
    }

    /**
     * 不交付时退订单绑定的那笔付款，待办按它的交易键建（一张订单可能另有异常付款的待办）。
     * 写退款待办、付款修订、退款回执都先锁订单行，在订单行上串行，之后的行锁先后不成环。
     */
    private void insertDeliveryRejectedRefund(String orderId, String missingPayment) {
        int intents = jdbc.update("INSERT INTO commerce_refund_intent(channel,transaction_id,order_sn,source,status) "
                + "SELECT channel,transaction_id,order_sn,'" + MallApi.RefundReason.DELIVERY_REJECTED.name() + "','PENDING' "
                + "FROM commerce_payment_receipt WHERE order_sn=?", orderId);
        if (intents != 1) {
            throw new MallException(503, missingPayment);
        }
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }
}
