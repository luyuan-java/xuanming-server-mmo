package com.game.mall;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

class MallOrderStoreTest {
    @Test void SKU缺游戏映射或总量越界一律拒绝并回滚库存(){try(var db=new MallTestDatabase()){db.sku(901,10);db.jdbc.update("DELETE FROM commerce_sku_grant WHERE sku_id=901");assertThatThrownBy(()->db.store.create("1",new MallApi.CreateOrder("unknown-sku-001", 901, 1, "fixture-account", "1"))).isInstanceOf(MallException.class);assertThat(db.count("oms_order")).isZero();assertThat(db.stock(901,"lock_stock")).isZero();db.jdbc.update("INSERT INTO commerce_sku_grant(sku_id,item_config_id,count_per_unit,title) VALUES(901,10,4096,'玄铁')");assertThatThrownBy(()->db.store.create("1",new MallApi.CreateOrder("over-sku-001", 901, 2, "fixture-account", "1"))).isInstanceOf(MallException.class);assertThat(db.count("oms_order")).isZero();assertThat(db.stock(901,"lock_stock")).isZero();}}
    private static final String BUYER = "18446744073709551615";

    @Test
    void 支付只读查单保留原买家金额与既有状态_不改变库存和付款事实() {
        try (var db = new MallTestDatabase()) {
            db.sku(1, 10);
            MallApi.Order order = db.store.create(BUYER, new MallApi.CreateOrder("payment-view-001", 1, 2, "fixture-account", "1"));
            db.jdbc.update("UPDATE pms_sku_stock SET price_minor=999 WHERE id=1");
            assertThat(db.store.paymentOrderView(order.orderId())).isEqualTo(order);
            assertThat(db.stock(1, "stock")).isEqualTo(10);
            assertThat(db.stock(1, "lock_stock")).isEqualTo(2);
            assertThat(db.count("commerce_payment_receipt")).isZero();
            assertThat(db.count("commerce_delivery_intent")).isZero();

            MallApi.Order cancelled = db.store.cancel(BUYER, new MallApi.OwnedOrder(order.orderId(), "fixture-account", "1"));
            assertThat(db.store.paymentOrderView(order.orderId())).isEqualTo(cancelled);
            MallApi.Order refundPending = db.store.recordTrustedPayment(payment(order, "ViewLatePayment"));
            assertThat(db.store.paymentOrderView(order.orderId())).isEqualTo(refundPending);
            assertThat(refundPending.state()).isEqualTo("REFUND_PENDING");
            assertThat(db.stock(1, "stock")).isEqualTo(10);
            assertThat(db.stock(1, "lock_stock")).isZero();
            assertThat(db.count("oms_order")).isEqualTo(1);
            assertThat(db.count("commerce_payment_receipt")).isEqualTo(1);
            assertThat(db.count("commerce_refund_intent")).isEqualTo(1);
            assertThat(db.count("commerce_delivery_intent")).isZero();
        }
    }

    @Test
    void 支付查单先拒绝非规范订单号_不存在与存储故障分别报告() {
        try (var db = new MallTestDatabase()) {
            for (String invalid : new String[]{null, "", " ", "ABCDEF00-0000-0000-0000-000000000001",
                    "abcdef00-0-0-0-1", "abcdef00-0000-0000-0000-000000000001 "}) {
                assertThatThrownBy(() -> db.store.paymentOrderView(invalid))
                        .isInstanceOfSatisfying(MallException.class, e -> assertThat(e.status()).isEqualTo(400));
            }
            String missing = "abcdef00-0000-0000-0000-000000000001";
            assertThatThrownBy(() -> db.store.paymentOrderView(missing))
                    .isInstanceOfSatisfying(MallException.class, e -> assertThat(e.status()).isEqualTo(404));
            assertThat(db.count("oms_order")).isZero();
            assertThat(db.count("commerce_buyer_guard")).isZero();
            db.jdbc.execute("DROP TABLE oms_order");
            assertThatThrownBy(() -> db.store.paymentOrderView("bad-id"))
                    .isInstanceOfSatisfying(MallException.class, e -> assertThat(e.status()).isEqualTo(400));
            assertThatThrownBy(() -> db.store.paymentOrderView(missing)).isInstanceOf(DataAccessException.class);
        }
    }

    @Test
    void 全uint64买家_价格快照_终态重放_不会重新预占() {
        try (var db = new MallTestDatabase()) {
            db.sku(1, 10);
            MallApi.CreateOrder request = new MallApi.CreateOrder("request-001", 1, 2, "fixture-account", "1");
            MallApi.Order first = db.store.create(BUYER, request);
            assertThat(first.buyerId()).isEqualTo(BUYER);
            assertThat(first.amountMinor()).isEqualTo(2500);
            assertThat(first.paymentDeadlineMs()).isEqualTo(1_900_000);
            db.jdbc.update("UPDATE pms_sku_stock SET price_minor=999 WHERE id=1");
            assertThat(db.store.create(BUYER, request)).isEqualTo(first);
            assertThat(db.count("oms_order")).isEqualTo(1);
            assertThat(db.stock(1, "lock_stock")).isEqualTo(2);
            assertThatThrownBy(() -> db.store.get("2", new MallApi.OwnedOrder(first.orderId(), "fixture-account", "1"))).isInstanceOfSatisfying(MallException.class, e -> assertThat(e.status()).isEqualTo(404));
            assertThat(db.store.cancel(BUYER, new MallApi.OwnedOrder(first.orderId(), "fixture-account", "1")).state()).isEqualTo("CANCELLED");
            assertThat(db.store.cancel(BUYER, new MallApi.OwnedOrder(first.orderId(), "fixture-account", "1")).state()).isEqualTo("CANCELLED");
            assertThat(db.store.create(BUYER, request).state()).isEqualTo("CANCELLED");
            assertThat(db.stock(1, "lock_stock")).isZero();
            assertThatThrownBy(() -> db.store.create("018", request)).isInstanceOf(MallException.class);
        }
    }

    @Test
    void 未付上限内原子计数_取消释放额度_同请求不重复占用() {
        try (var db = new MallTestDatabase()) {
            db.sku(1, 20);
            List<MallApi.Order> orders = new ArrayList<>();
            for (int i = 0; i < 5; i++) orders.add(db.store.create(BUYER, new MallApi.CreateOrder("pending-00" + i, 1, 1, "fixture-account", "1")));
            assertThatThrownBy(() -> db.store.create(BUYER, new MallApi.CreateOrder("pending-006", 1, 1, "fixture-account", "1")))
                    .isInstanceOfSatisfying(MallException.class, e -> assertThat(e.status()).isEqualTo(429));
            assertThat(db.store.create(BUYER, new MallApi.CreateOrder("pending-000", 1, 1, "fixture-account", "1"))).isEqualTo(orders.getFirst());
            db.store.cancel(BUYER, new MallApi.OwnedOrder(orders.getFirst().orderId(), "fixture-account", "1"));
            db.store.create(BUYER, new MallApi.CreateOrder("pending-006", 1, 1, "fixture-account", "1"));
            assertThat(db.stock(1, "lock_stock")).isEqualTo(5);
        }
    }

    @Test
    void 大小写不同的不透明请求号与渠道流水保持独立() {
        try (var db = new MallTestDatabase()) {
            db.sku(1, 10);
            MallApi.Order first = db.store.create(BUYER, new MallApi.CreateOrder("OpaqueAA", 1, 1, "fixture-account", "1"));
            MallApi.Order second = db.store.create(BUYER, new MallApi.CreateOrder("opaqueAA", 1, 1, "fixture-account", "1"));
            assertThat(first.orderId()).isNotEqualTo(second.orderId());
            db.store.recordTrustedPayment(payment(first, "TxA"));
            db.store.recordTrustedPayment(payment(second, "txa"));
            assertThat(db.count("commerce_payment_receipt")).isEqualTo(2);
            assertThat(db.count("commerce_delivery_intent")).isEqualTo(2);
            assertThat(db.stock(1, "stock")).isEqualTo(8);
        }
    }

    @Test
    void 多副本同业务请求并发只预占一次() throws Exception {
        try (var db = new MallTestDatabase(); var workers = Executors.newFixedThreadPool(8)) {
            db.sku(1, 20);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<MallApi.Order>> replies = new ArrayList<>();
            for (int i = 0; i < 16; i++) replies.add(workers.submit(() -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return db.store.create(BUYER, new MallApi.CreateOrder("same-request-001", 1, 1, "fixture-account", "1"));
            }));
            start.countDown();
            String first = replies.getFirst().get(10, TimeUnit.SECONDS).orderId();
            for (Future<MallApi.Order> reply : replies) assertThat(reply.get(10, TimeUnit.SECONDS).orderId()).isEqualTo(first);
            assertThat(db.count("oms_order")).isEqualTo(1);
            assertThat(db.stock(1, "lock_stock")).isEqualTo(1);
        }
    }

    @Test
    void 多买家争最后库存只成功一笔() throws Exception {
        try (var db = new MallTestDatabase(); var workers = Executors.newFixedThreadPool(8)) {
            db.sku(1, 1);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> replies = new ArrayList<>();
            for (int i = 1; i <= 16; i++) {
                String buyer = Integer.toString(i);
                replies.add(workers.submit(() -> {
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    try { db.store.create(buyer, new MallApi.CreateOrder("last-stock-001", 1, 1, "fixture-account", "1")); return true; }
                    catch (MallException denied) { assertThat(denied.status()).isEqualTo(409); return false; }
                }));
            }
            start.countDown();
            int successful = 0;
            for (Future<Boolean> reply : replies) if (reply.get(10, TimeUnit.SECONDS)) successful++;
            assertThat(successful).isEqualTo(1);
            assertThat(db.count("oms_order")).isEqualTo(1);
            assertThat(db.stock(1, "stock")).isEqualTo(1);
            assertThat(db.stock(1, "lock_stock")).isEqualTo(1);
        }
    }

    @Test
    void 付款取消竞态只有一个终态_收据与交付意图不分离() throws Exception {
        try (var db = new MallTestDatabase(); var workers = Executors.newFixedThreadPool(2)) {
            db.sku(1, 20);
            for (int i = 0; i < 10; i++) {
                MallApi.Order order = db.store.create(BUYER, new MallApi.CreateOrder("racing-order-00" + i, 1, 1, "fixture-account", "1"));
                CountDownLatch start = new CountDownLatch(1);
                Future<Boolean> cancel = workers.submit(() -> compete(start, () -> db.store.cancel(BUYER, new MallApi.OwnedOrder(order.orderId(), "fixture-account", "1"))));
                Future<Boolean> pay = workers.submit(() -> compete(start, () -> db.store.recordTrustedPayment(payment(order, order.orderId()))));
                start.countDown();
                boolean cancelled = cancel.get(10, TimeUnit.SECONDS);
                boolean paid = pay.get(10, TimeUnit.SECONDS);
                assertThat(paid).isTrue();
                assertThat(db.store.get(BUYER, new MallApi.OwnedOrder(order.orderId(), "fixture-account", "1")).state()).isEqualTo(cancelled ? "REFUND_PENDING" : "DELIVERY_PENDING");
                assertThat(db.stock(1, "lock_stock")).isZero();
                assertThat(db.count("commerce_payment_receipt")).isEqualTo(db.count("commerce_delivery_intent")+db.count("commerce_refund_intent"));
                assertThat(db.stock(1, "stock") + db.count("commerce_delivery_intent")).isEqualTo(20);
            }
        }
    }

    @Test
    void 重放支付无重复扣减_跨订单盗用流水失败_错金额与重复付款记入异常退款待办() {
        try (var db = new MallTestDatabase()) {
            db.sku(1, 10);
            MallApi.Order first = db.store.create(BUYER, new MallApi.CreateOrder("payment-first", 1, 1, "fixture-account", "1"));
            MallApi.Order second = db.store.create(BUYER, new MallApi.CreateOrder("payment-second", 1, 1, "fixture-account", "1"));
            // 金额不符：记录异常付款并入队退款待办（AMOUNT_MISMATCH），不绑定原订单、不改库存
            MallApi.PaymentOutcome mismatch = db.store.recordTrustedPaymentOutcome(
                    new MallApi.Payment(first.orderId(), "test-channel", "Wrong", 1, "CNY"));
            assertThat(mismatch.order().state()).isEqualTo("AWAITING_PAYMENT");
            assertThat(mismatch.refundReason()).isEqualTo(MallApi.RefundReason.AMOUNT_MISMATCH);
            assertThat(db.count("commerce_abnormal_payment")).isEqualTo(1);
            assertThat(db.count("commerce_refund_intent")).isEqualTo(1);
            // 正常付款与同流水重放
            assertThat(db.store.recordTrustedPayment(payment(first, "TxSame")).state()).isEqualTo("DELIVERY_PENDING");
            assertThat(db.store.recordTrustedPayment(payment(first, "TxSame")).state()).isEqualTo("DELIVERY_PENDING");
            // 已付订单再来一笔不同流水：DUPLICATE_PAYMENT
            MallApi.PaymentOutcome dup = db.store.recordTrustedPaymentOutcome(payment(first, "TxDuplicate"));
            assertThat(dup.order().state()).isEqualTo("DELIVERY_PENDING");
            assertThat(dup.refundReason()).isEqualTo(MallApi.RefundReason.DUPLICATE_PAYMENT);
            // 跨订单复用同一流水仍报 409
            assertThatThrownBy(() -> db.store.recordTrustedPayment(payment(second, "TxSame")))
                    .isInstanceOfSatisfying(MallException.class, e -> assertThat(e.status()).isEqualTo(409));
            assertThat(db.stock(1, "stock")).isEqualTo(9);
            assertThat(db.stock(1, "lock_stock")).isEqualTo(1);
            assertThat(db.count("commerce_payment_receipt")).isEqualTo(3);
            assertThat(db.count("commerce_delivery_intent")).isEqualTo(1);
            assertThat(db.count("commerce_refund_intent")).isEqualTo(2);
        }
    }

    @Test
    void 交付意图写入失败时付款收据库存状态全部回滚() {
        try (var db = new MallTestDatabase()) {
            db.sku(1, 10);
            MallApi.Order order = db.store.create(BUYER, new MallApi.CreateOrder("rollback-order", 1, 1, "fixture-account", "1"));
            db.jdbc.execute("DROP TABLE commerce_delivery_intent");
            assertThatThrownBy(() -> db.store.recordTrustedPayment(payment(order, "RollbackTx"))).isInstanceOf(DataAccessException.class);
            assertThat(db.store.get(BUYER, new MallApi.OwnedOrder(order.orderId(), "fixture-account", "1")).state()).isEqualTo("AWAITING_PAYMENT");
            assertThat(db.count("commerce_payment_receipt")).isZero();
            assertThat(db.stock(1, "stock")).isEqualTo(10);
            assertThat(db.stock(1, "lock_stock")).isEqualTo(1);
        }
    }

    @Test
    void 超过支付窗口加宽限仍未付款的订单被取消并释放预占_宽限内与已付款的不动() {
        try (var db = new MallTestDatabase()) {
            db.sku(1, 5);
            var unpaid = db.store.create(BUYER, new MallApi.CreateOrder("expire-order-001", 1, 2, "fixture-account", "1"));
            var paid = db.store.create(BUYER, new MallApi.CreateOrder("expire-order-002", 1, 1, "fixture-account", "1"));
            db.store.recordTrustedPayment(payment(paid, "expire-paid-002"));
            long due = unpaid.paymentDeadlineMs() + MallOrderStore.EXPIRY_GRACE_MS;
            assertThat(at(db, due - 1).expireOverdueOrders()).as("宽限期内不提前取消").isZero();
            assertThat(db.stock(1, "lock_stock")).isEqualTo(2);
            assertThat(at(db, due).expireOverdueOrders()).isEqualTo(1);
            assertThat(at(db, due).expireOverdueOrders()).as("重复扫描幂等").isZero();
            assertThat(db.store.paymentOrderView(unpaid.orderId()).state()).isEqualTo("CANCELLED");
            assertThat(db.store.paymentOrderView(paid.orderId()).state()).isEqualTo("DELIVERY_PENDING");
            assertThat(db.stock(1, "lock_stock")).isZero();
            assertThat(db.stock(1, "stock")).as("未付款的取消不扣库存").isEqualTo(4);
            // 取消之后渠道才到的付款照常走迟到退款，不会把订单复活。
            assertThat(db.store.recordTrustedPayment(payment(unpaid, "expire-late-001")).state()).isEqualTo("REFUND_PENDING");
        }
    }

    private static MallOrderStore at(MallTestDatabase db, long nowMs) {
        return new MallOrderStore(db.jdbc, new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.source),
                java.time.Clock.fixed(java.time.Instant.ofEpochMilli(nowMs), java.time.ZoneOffset.UTC), MallTestDatabase.properties());
    }

    @Test
    void 订单列表按下单先后翻页_同一毫秒的按订单号接着翻() {
        try (var db = new MallTestDatabase()) {
            db.sku(1, 5);
            List<String> sameMs = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                sameMs.add(db.store.create(BUYER, new MallApi.CreateOrder("list-page-00" + i, 1, 1, "fixture-account", "1")).orderId());
            }
            sameMs.sort(null);
            String earlier = at(db, 999_000).create(BUYER, new MallApi.CreateOrder("list-page-009", 1, 1, "fixture-account", "1")).orderId();
            var first = db.store.list(BUYER, new DeliveryApi.OrderPage("", 2, "fixture-account", "1"));
            assertThat(first).extracting(MallApi.Order::orderId).containsExactly(earlier, sameMs.get(0));
            assertThat(db.store.list(BUYER, new DeliveryApi.OrderPage(sameMs.get(0), 10, "fixture-account", "1")))
                    .extracting(MallApi.Order::orderId).containsExactly(sameMs.get(1), sameMs.get(2));
        }
    }

    @Test
    void 交付待办按订单号翻页_游标是最后处理到的单_到头为空串_畸形游标拒绝() {
        try (var db = new MallTestDatabase()) {
            db.sku(1, 5);
            List<String> orders = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                var order = db.store.create(BUYER, new MallApi.CreateOrder("poll-page-00" + i, 1, 1, "fixture-account", "1"));
                db.store.recordTrustedPayment(payment(order, "poll-pay-00" + i));
                orders.add(order.orderId());
            }
            orders.sort(null);
            var delivery = new DeliveryStore(db.jdbc, new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.source),
                    MallTestDatabase.properties(), com.game.common.RunMode.TEST);
            var first = delivery.poll(new DeliveryApi.Poll(2, "")).entries();
            assertThat(first).extracting(entry -> entry.intent().orderId()).containsExactly(orders.get(0), orders.get(1));
            assertThat(first).extracting(DeliveryApi.Entry::cursor).containsExactly(orders.get(0), orders.get(1));
            assertThat(delivery.poll(new DeliveryApi.Poll(2, orders.get(1))).entries()).singleElement().satisfies(entry -> {
                assertThat(entry.intent().orderId()).isEqualTo(orders.get(2));
                assertThat(entry.cursor()).isEmpty();
            });
            assertThatThrownBy(() -> delivery.poll(new DeliveryApi.Poll(2, "v1:0:" + orders.get(0))))
                    .isInstanceOfSatisfying(MallException.class, e -> assertThat(e.status()).isEqualTo(400));
        }
    }

    @Test
    void 列表与按请求号重放都带绑定付款的最新修订号() {
        try (var db = new MallTestDatabase()) {
            db.sku(1, 5);
            var request = new MallApi.CreateOrder("revision-view-001", 1, 1, "fixture-account", "1");
            var order = db.store.create(BUYER, request);
            db.store.recordTrustedPayment(payment(order, "revision-view-pay"));
            new PaymentRevisionStore(db.jdbc, new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.source), java.time.Clock.systemUTC(),
                    MallTestDatabase.properties(), com.game.common.RunMode.TEST)
                    .record(new MallApi.Revision(order.orderId(), "test-channel", "revision-view-pay", 1, "REVOKED"));
            var view = db.store.paymentOrderView(order.orderId());
            assertThat(view.state()).isEqualTo("REVERSING");
            assertThat(view.paymentRevision()).isEqualTo(1);
            assertThat(db.store.list(BUYER, new DeliveryApi.OrderPage("", 10, "fixture-account", "1"))).containsExactly(view);
            assertThat(db.store.create(BUYER, request)).isEqualTo(view);
        }
    }

    @Test
    void 货币商品按数量冻结与下发_越过单笔上限或两种发放物都有的商品不能下单() {
        try (var db = new MallTestDatabase()) {
            db.sku(1, 10);
            db.jdbc.update("UPDATE commerce_sku_grant SET item_config_id=0,count_per_unit=0,currency_type=1,currency_amount=180 WHERE sku_id=1");
            var order = db.store.create(BUYER, new MallApi.CreateOrder("currency-order-001", 1, 3, "fixture-account", "1"));
            db.store.recordTrustedPayment(payment(order, "currency-pay-001"));
            var delivery = new DeliveryStore(db.jdbc, new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.source),
                    MallTestDatabase.properties(), com.game.common.RunMode.TEST);
            assertThat(delivery.poll(10)).singleElement().satisfies(intent -> {
                assertThat(intent.itemConfigId()).isZero();
                assertThat(intent.itemCount()).isZero();
                assertThat(intent.currencyType()).isEqualTo(1);
                assertThat(intent.currencyAmount()).isEqualTo(540);
            });
            db.jdbc.update("UPDATE commerce_sku_grant SET currency_amount=? WHERE sku_id=1", DeliveryStore.MAX_CURRENCY_GRANT);
            assertThatThrownBy(() -> db.store.create(BUYER, new MallApi.CreateOrder("currency-order-002", 1, 2, "fixture-account", "1")))
                    .isInstanceOfSatisfying(MallException.class, e -> assertThat(e.status()).isEqualTo(409));
            assertThatThrownBy(() -> db.jdbc.update("UPDATE commerce_sku_grant SET item_config_id=10,count_per_unit=1 WHERE sku_id=1"))
                    .as("两种发放物都有由表约束拦下").isInstanceOf(DataAccessException.class);
            assertThat(db.stock(1, "lock_stock")).isZero();
            // 冻结之后条款坏了：不猜，按存储损坏报错。
            db.jdbc.update("UPDATE commerce_order_grant SET item_config_id=10,count_per_unit=1");
            assertThatThrownBy(() -> delivery.poll(10)).isInstanceOfSatisfying(MallException.class, e -> assertThat(e.status()).isEqualTo(503));
        }
    }

    private static MallApi.Payment payment(MallApi.Order order, String transaction) {
        return new MallApi.Payment(order.orderId(), "test-channel", transaction, order.amountMinor(), order.currency());
    }

    private static boolean compete(CountDownLatch start, Runnable operation) throws Exception {
        assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
        try { operation.run(); return true; }
        catch (MallException denied) { assertThat(denied.status()).isEqualTo(409); return false; }
    }
}
