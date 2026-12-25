package com.game.trade.commerce;

import static com.game.trade.commerce.CommerceRules.*;

import com.fasterxml.jackson.databind.*;
import com.game.common.deadline.Deadline;
import com.game.proto.AssetBundle;
import com.game.proto.CurrencyAmount;
import com.game.proto.common.base.CurrencyType;
import com.game.proto.ItemGrant;
import com.game.proto.trade.*;
import com.game.trade.store.pb.TradeCommerceRow;
import com.google.protobuf.Message;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Duration;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Mall官方库存与游戏资产之间的可信接缝；HTTP未知时原订单与seq原样保留。 */
public final class OfficialMallClient implements AutoCloseable {
    static final class HttpFailure extends IllegalStateException {
        private final int status;
        HttpFailure(int status) { super("商城HTTP请求失败：" + status); this.status = status; }
        int status() { return status; }
    }
    private final OfficialMallProperties p;
    private final CommerceEngine e;
    private final ObjectMapper json;
    // 只由 CommerceRuntime 的恢复线程推进；进程重启从头重放，SQL 请求键保持原合同和 seq。
    private static final String ORDER_ID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private String deliveryCursor = "";
    private String reversalCursor = "";
    private final HttpClient http = HttpClient.newBuilder()
                                        .connectTimeout(Duration.ofSeconds(2))
                                        .followRedirects(HttpClient.Redirect.NEVER)
                                        .build();
    public OfficialMallClient(OfficialMallProperties p, CommerceEngine e, ObjectMapper json) {
        this.p = p;
        this.e = e;
        this.json = json;
        URI base = URI.create(p.url());
        if (!Set.of("http", "https").contains(base.getScheme()) || base.getHost() == null || base.getUserInfo() != null
            || base.getRawQuery() != null || base.getFragment() != null || !Set.of("", "/").contains(base.getPath()))
            throw new IllegalArgumentException("商城HTTP地址非法");
    }
    JsonNode call(String role, String subject, String method, String path, Object input, Deadline d)
        throws Exception {
        CommerceStore.active(d);
        byte[] body = input == null ? new byte[0] : json.writeValueAsBytes(input);
        String stamp = Long.toString(System.currentTimeMillis()), nonce = UUID.randomUUID().toString().replace("-", "");
        String canonical = String.join("\n", "v1", role, subject, stamp, nonce, method, path,
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(
            (role.equals("delivery") ? p.deliverySecret() : p.gatewaySecret()).getBytes(StandardCharsets.UTF_8),
            "HmacSHA256"));
        var reqBuilder = HttpRequest.newBuilder(URI.create(p.url().replaceAll("/$", "") + path))
                          .timeout(Duration.ofMillis(Math.max(1, Math.min(2500, d.remainingMillis()))))
                          .header("Content-Type", "application/json")
                          .header("X-Commerce-Subject", subject)
                          .header("X-Commerce-Timestamp", stamp)
                          .header("X-Commerce-Nonce", nonce)
                          .header("X-Commerce-Signature",
                              HexFormat.of().formatHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8))));
        var parentTrace = com.game.common.trace.TraceContext.current();
        var clientSpan = parentTrace == null ? null : parentTrace.newChild();
        if (clientSpan != null) {
            reqBuilder.header(com.game.common.trace.TraceContext.TRACEPARENT_HEADER, clientSpan.toTraceparent());
        }
        var request = reqBuilder.method(method, HttpRequest.BodyPublishers.ofByteArray(body)).build();
        long startNano = System.currentTimeMillis() * 1_000_000L;
        boolean fault = false;
        String errMsg = "";
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var in = response.body()) {
                byte[] raw = in.readNBytes(262145);
                if (raw.length > 262144)
                    throw new IllegalStateException("商城应答越界");
                if (response.statusCode() != 200) {
                    if (response.statusCode() >= 500) {
                        fault = true;
                        errMsg = "HTTP_" + response.statusCode();
                    }
                    throw new HttpFailure(response.statusCode());
                }
                return raw.length == 0 ? json.createObjectNode() : json.readTree(raw);
            }
        } catch (HttpFailure hf) {
            throw hf;
        } catch (Exception ex) {
            fault = true;
            errMsg = ex.getClass().getSimpleName();
            throw ex;
        } finally {
            if (clientSpan != null) {
                com.game.common.trace.OtlpHttpSpanExporter.recordGlobal(new com.game.common.trace.OtlpHttpSpanExporter.SpanRecord(
                        clientSpan.traceId(), clientSpan.spanId(), clientSpan.parentSpanId(),
                        "mall/" + method + " " + path.replaceAll("/[0-9]+", "/{id}"),
                        com.game.common.trace.OtlpHttpSpanExporter.SpanKind.CLIENT,
                        startNano, System.currentTimeMillis() * 1_000_000L,
                        fault, errMsg, java.util.Map.of("http.method", method)));
            }
        }
    }
    public Message client(String method, com.game.api.proto.SessionContext actor, Message input, Deadline d) throws Exception {
        if (actor == null || actor.getPlayerId() == 0 || actor.getAccount().isEmpty() || actor.getOwnerRevision() <= 0)
            throw new Refusal(INVALID);
        long player = actor.getPlayerId();
        String subject = Long.toUnsignedString(player);
        if (method.equals("ListOfficialSkus")) {
            var in = (ListOfficialSkusRequest) input;
            var out = ListOfficialSkusResponse.newBuilder();
            for (var sku : call("gateway", subject, "POST", "/api/skus/list",
                     Map.of("afterSkuId", in.getAfterSkuId(), "limit", Math.min(Math.max(1, in.getLimit()), 100)), d)
                     .path("skus")) {
                long id = sku.path("skuId").asLong();
                if (Long.compareUnsigned(id, in.getAfterSkuId()) <= 0)
                    continue;
                out.addSkus(OfficialSkuView.newBuilder()
                                .setSkuId(id)
                                .setPriceMinor(sku.path("priceMinor").asLong())
                                .setCurrency(sku.path("currency").asText())
                                .setAvailable(sku.path("available").asLong())
                                .setGrantItemConfigId(sku.path("itemConfigId").asInt())
                                .setGrantItemCount(sku.path("countPerUnit").asInt())
                                .setGrantCurrencyType(sku.path("currencyType").asInt())
                                .setGrantCurrencyAmount(sku.path("currencyAmount").asLong()))
                    .setNextSkuId(id);
                if (out.getSkusCount() >= Math.min(Math.max(1, in.getLimit()), 100))
                    break;
            }
            return out.build();
        }
        JsonNode order;
        if (method.equals("CreateOfficialOrder")) {
            var in = (CreateOfficialOrderRequest) input;
            order = call("gateway", subject, "POST", "/api/orders",
                Map.of("requestId", in.getClientRequestId(), "skuId", in.getSkuId(), "quantity", in.getQuantity(),
                    "buyerAccount",actor.getAccount(),"buyerOwnerRevision",Long.toUnsignedString(actor.getOwnerRevision())), d);
        } else {
            String id = method.equals("GetCommerceOrder") ? ((GetCommerceOrderRequest) input).getOrderId()
                                                          : ((CancelCommerceOrderRequest) input).getOrderId();
            if (!id.matches(ORDER_ID))
                throw new Refusal(INVALID);
            boolean cancel = method.equals("CancelCommerceOrder");
            order = call("gateway", subject, "POST", cancel ? "/api/orders/cancel" : "/api/orders/query",
                Map.of("orderId",id,"buyerAccount",actor.getAccount(),"buyerOwnerRevision",Long.toUnsignedString(actor.getOwnerRevision())), d);
        }
        return answer(order, player);
    }
    public List<CommerceOrderView> list(com.game.api.proto.SessionContext actor, String after, int limit, Deadline d) throws Exception {
        if (actor == null || actor.getPlayerId() == 0 || actor.getAccount().isEmpty() || actor.getOwnerRevision() <= 0)
            throw new Refusal(INVALID);
        long player = actor.getPlayerId();
        List<CommerceOrderView> result = new ArrayList<>();
        for (var node : call("gateway", Long.toUnsignedString(player), "POST", "/api/orders/list",
                 Map.of("afterOrderId", after, "limit", limit,"buyerAccount",actor.getAccount(),"buyerOwnerRevision",Long.toUnsignedString(actor.getOwnerRevision())), d))
            result.add(answer(node, player).getOrder());
        return result;
    }
    private CommerceOrderResponse answer(JsonNode order, long player) {
        if (!order.path("buyerId").asText().equals(Long.toUnsignedString(player)))
            throw new IllegalStateException("商城订单主体不匹配");
        int state = orderState(order.path("state").asText());
        return CommerceOrderResponse.newBuilder()
            .setOrder(CommerceOrderView.newBuilder()
                    .setOrderId(order.path("orderId").asText())
                    .setKindValue(1)
                    .setStateValue(state)
                    .setVersion(orderVersion(order.path("paymentRevision").asInt(), state))
                    .setBuyerPlayerId(player)
                    .setAmount(order.path("amountMinor").asLong())
                    .setCurrency(order.path("currency").asText())
                    .setRelatedId(order.path("skuId").asText()))
            .setServerNowMs(System.currentTimeMillis())
            .build();
    }
    /** 商城订单状态对应的 {@code CommerceOrderState}。 */
    static int orderState(String mallState) {
        return switch (mallState) {
            case "AWAITING_PAYMENT" -> 2;
            case "DELIVERY_PENDING" -> 4;
            case "DELIVERED" -> 5;
            case "CANCELLED" -> 7;
            case "REFUND_PENDING" -> 8;
            case "REFUNDED" -> 9;
            case "MANUAL" -> 10;
            case "REVERSING" -> 12;
            case "REVERSED" -> 13;
            default -> throw new IllegalStateException("商城订单状态未知");
        };
    }
    /**
     * 商城订单给客户端的版本号，只增不减：付款修订号（渠道每撤销、撤回一次加一）在高位，同一修订号内按生命周期排先后。
     * 直接拿状态值当版本号的话，扣回中 12 → 已交付 5 会倒退，客户端按版本号去旧的缓存就再也不更新了。
     */
    static long orderVersion(int paymentRevision, int state) {
        int rank = switch (state) {
            case 2 -> 1;
            case 4 -> 2;
            case 7, 12 -> 3;
            case 8 -> 4;
            case 10 -> 6;
            default -> 5;
        };
        return (long) paymentRevision << 4 | rank;
    }
    /**
     * 找回或新建这张订单的交付合同，并把商城报来的付款修订号（没有为 0）记上，只增不减。
     */
    private TradeCommerceRow contract(JsonNode intent, int paymentRevision, Deadline d) throws Exception {
        var row = accept(intent, paymentRevision, d);
        return paymentRevision == 0 ? row : e.applyPaymentRevision(row.getCommerceId(), paymentRevision, d);
    }
    /**
     * 意图里的发放物转成资产包：物品（itemConfigId × itemCount）或货币（currencyType × currencyAmount，如充值灵石包）二选一；
     * 两种都有、都没有、越界或币种不认识都拒绝。货币种类 0 是银两，有没有货币发放看数量。
     */
    static AssetBundle officialBundle(JsonNode in) {
        int config = in.path("itemConfigId").asInt(), count = in.path("itemCount").asInt(), currency = in.path("currencyType").asInt();
        long amount = in.path("currencyAmount").asLong();
        if (config > 0 && count >= 1 && count <= 4096 && currency == 0 && amount == 0)
            return AssetBundle.newBuilder().addItems(ItemGrant.newBuilder().setConfigId(config).setCount(count)).build();
        if (config == 0 && count == 0 && amount > 0 && CurrencyType.forNumber(currency) != null)
            return AssetBundle.newBuilder().addCurrencies(CurrencyAmount.newBuilder().setCurrencyType(currency).setAmount(amount)).build();
        throw new Refusal(INVALID);
    }
    /** {@code paymentRevision} 只在新建时用；已有的合同原样返回，修订号由 {@link #contract} 另行记上。 */
    private TradeCommerceRow accept(JsonNode in, int paymentRevision, Deadline d) throws Exception {
        long player = Long.parseUnsignedLong(in.path("buyerId").asText());
        String account = RmbConsignmentClient.text(in,"buyerAccount"), rawRevision = RmbConsignmentClient.text(in,"buyerOwnerRevision");
        long revision = CommerceClientService.id(rawRevision);
        if (account.isEmpty()) throw new Refusal(INVALID);
        String order = in.path("orderId").asText();
        AssetBundle bundle = officialBundle(in);
        if (player == 0 || !order.matches("[0-9a-f-]{36}") || in.path("quantity").asInt() <= 0)
            throw new Refusal(INVALID);
        String key = CommerceEngine.key("official", player, order);
        var digest = CommerceEngine.sha(json.writeValueAsBytes(in));
        var old = e.store.byRequest(key);
        if (old != null) {
            if (!old.getRequestDigest().equals(digest))
                throw new Refusal(REQUEST_CONFLICT);
            return old;
        }
        long now = e.clock.getAsLong();
        boolean revoked = (paymentRevision & 1) == 1;
        var workflow = TradeCommerceWorkflow.newBuilder()
                           .setStage(STAGE_OFFICIAL_DELIVER)
                           .setPaymentRevision(paymentRevision)
                           .setPaymentRevoked(revoked)
                           .setExternalOrderSn(order)
                           .setSkuId(in.path("skuId").asLong())
                           .setSkuQuantity(in.path("quantity").asInt())
                           .setExternalAmount(in.path("amountMinor").asLong())
                           .setExternalCurrency(in.path("currency").asText())
                           .setBuyerIdentity(TradeRoleIdentity.newBuilder().setAccount(account).setOwnerRevision(revision))
                           .setOfficialBundle(bundle);
        var row = TradeCommerceRow.newBuilder()
                      .setCommerceId(e.ids.getAsLong())
                      .setRequestKey(key)
                      .setRequestDigest(digest)
                      .setKind(1)
                      .setStatus(DELIVERING)
                      .setBuyerPlayerId(player)
                      .setCreatedMs(now)
                      .setUpdatedMs(now)
                      .setVersion(1)
                      .setWorkflowProto(workflow.build().toByteString())
                      .build();
        try {
            return e.store.transaction(d, c -> {
                var accepted = row.toBuilder();
                if (revoked) {
                    // 付款已被渠道撤销：不发放，也就不看角色归属，直接记下「不持有」的终局。
                    accepted.setStatus(CANCELLED).setWorkflowProto(workflow.setStage(STAGE_OFFICIAL_REVERSED).build().toByteString());
                } else {
                    try { com.game.common.player.PlayerSessionAuthority.lock(c,player,account,revision,2); }
                    catch (SecurityException ownershipChanged) {
                        // 买家角色已不归下单时的主人，还没发过任何资产指令：先记下「不交付、退原款」的终局再回报商城，别的副本就不会改发给新主。
                        accepted.setStatus(CANCELLED).setWorkflowProto(workflow.setStage(STAGE_OFFICIAL_REFUND).build().toByteString());
                    }
                }
                CommerceStore.insert(c, "trade_commerce", accepted.build());
                return accepted.build();
            });
        } catch (java.sql.SQLException raced) {
            var stored = e.store.byRequest(key);
            if (stored != null && stored.getRequestDigest().equals(digest))
                return stored;
            throw raced;
        }
    }
    public void tick(Deadline d) throws Exception {
        Exception firstFailure = null;
        try {
            tickDeliveries(d);
        } catch (Exception failure) {
            firstFailure = failure;
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                throw failure;
            }
        }
        if (d.remainingMillis() >= 300) {
            try {
                tickReversals(d);
            } catch (Exception failure) {
                if (firstFailure == null) {
                    firstFailure = failure;
                } else if (firstFailure != failure) {
                    firstFailure.addSuppressed(failure);
                }
                if (failure instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        if (firstFailure != null) {
            throw firstFailure;
        }
    }

    private void tickDeliveries(Deadline d) throws Exception {
        Exception firstFailure = null;
        var entries = deliveryPage(call("delivery", "trade", "POST", "/internal/deliveries/poll",
            Map.of("limit", 20, "cursor", deliveryCursor), d), deliveryCursor);
        if (entries.isEmpty()) {
            deliveryCursor = "";
            return;
        }
        for (var entry : entries) {
            if (d.remainingMillis() < 300)
                break;
            boolean interrupted = false;
            try {
                // 只把原 Intent 交给 accept；分页包装绝不进入已有请求摘要。
                deliverIntent(entry, Deadline.after(Math.min(2500, d.remainingMillis())));
            } catch (Exception failure) {
                if (firstFailure == null)
                    firstFailure = failure;
                else if (firstFailure != failure)
                    firstFailure.addSuppressed(failure);
                if (failure instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    interrupted = true;
                }
            }
            // 只有实际尝试过的项才能推进；失败项仍由商城保留，下轮绕回重试。
            deliveryCursor = entry.cursor();
            if (interrupted)
                break;
        }
        if (firstFailure != null)
            throw firstFailure;
    }

    /** 拉取一页商城扣回待办（/internal/reversals/poll），写入付款修订号并在合同收敛后提交扣回回执。 */
    void tickReversals(Deadline d) throws Exception {
        Exception firstFailure = null;
        var entries = reversalPage(call("delivery", "trade", "POST", "/internal/reversals/poll",
            Map.of("limit", 20, "cursor", reversalCursor), d), reversalCursor);
        if (entries.isEmpty()) {
            reversalCursor = "";
            return;
        }
        for (var entry : entries) {
            if (d.remainingMillis() < 300)
                break;
            boolean interrupted = false;
            try {
                reconcileReversal(entry, Deadline.after(Math.min(2500, d.remainingMillis())));
            } catch (Exception failure) {
                if (firstFailure == null)
                    firstFailure = failure;
                else if (firstFailure != failure)
                    firstFailure.addSuppressed(failure);
                if (failure instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    interrupted = true;
                }
            }
            reversalCursor = entry.cursor();
            if (interrupted)
                break;
        }
        if (firstFailure != null)
            throw firstFailure;
    }

    /** {@code paymentRevision}：订单绑定付款的最新修订号（被渠道撤销，或撤销又被撤回过），没有为 0。人民币寄售的交付页不带。 */
    record DeliveryEntry(JsonNode intent, String cursor, int paymentRevision) {}
    record ReversalEntry(JsonNode intent, int revision, boolean entitled, String cursor) {}
    /**
     * 待办页一项的游标。页从请求的游标之后起、按订单号严格升序，游标就是本项的订单号；只有最后一项可以是空串，表示这一轮到头、
     * 下轮从头再来。不合这个规矩就整页拒收。
     */
    private static String pageCursor(JsonNode entry, String previousOrder, boolean last) {
        String order = entry.path("intent").path("orderId").asText(), cursor = entry.path("cursor").textValue();
        if (order.compareTo(previousOrder) <= 0)
            throw new IllegalStateException("mall pending page is not in ascending order id");
        if (cursor.isEmpty() ? !last : !cursor.equals(order) || !order.matches(ORDER_ID))
            throw new IllegalStateException("mall pending page cursor is invalid");
        return cursor;
    }
    /** 先校验完整包装，再开始任何副作用；业务内容错误留给逐项尝试处理。 */
    static List<DeliveryEntry> deliveryPage(JsonNode page, String requestedCursor) {
        if (!page.isObject() || !page.path("entries").isArray() || page.path("entries").size() > 20)
            throw new IllegalStateException("商城交付页包装非法");
        String previousOrder = requestedCursor;
        List<DeliveryEntry> result = new ArrayList<>();
        var entries = page.path("entries");
        for (int i = 0; i < entries.size(); i++) {
            var entry = entries.get(i);
            if (!entry.isObject() || !entry.path("intent").isObject() || !entry.path("cursor").isTextual())
                throw new IllegalStateException("商城交付项包装非法");
            var revision = entry.path("paymentRevision");
            if (!revision.isMissingNode() && (!revision.isInt() || revision.intValue() < 0))
                throw new IllegalStateException("mall delivery entry has an invalid payment revision");
            String cursor = pageCursor(entry, previousOrder, i == entries.size() - 1);
            previousOrder = entry.path("intent").path("orderId").asText();
            result.add(new DeliveryEntry(entry.path("intent"), cursor, revision.asInt()));
        }
        return result;
    }
    static List<ReversalEntry> reversalPage(JsonNode page, String requestedCursor) {
        if (!page.isObject() || !page.path("entries").isArray() || page.path("entries").size() > 20)
            throw new IllegalStateException("商城扣回页包装非法");
        String previousOrder = requestedCursor;
        List<ReversalEntry> result = new ArrayList<>();
        var entries = page.path("entries");
        for (int i = 0; i < entries.size(); i++) {
            var entry = entries.get(i);
            if (!entry.isObject() || !entry.path("intent").isObject() || !entry.path("cursor").isTextual()
                    || !entry.path("revision").isInt() || entry.path("revision").intValue() < 1
                    || !entry.path("entitled").isBoolean())
                throw new IllegalStateException("商城扣回项包装非法");
            int revision = entry.path("revision").intValue();
            boolean entitled = entry.path("entitled").booleanValue();
            if (entitled != ((revision & 1) == 0))
                throw new IllegalStateException("商城扣回项修订号与应持有奇偶不符");
            String cursor = pageCursor(entry, previousOrder, i == entries.size() - 1);
            previousOrder = entry.path("intent").path("orderId").asText();
            result.add(new ReversalEntry(entry.path("intent"), revision, entitled, cursor));
        }
        return result;
    }

    private void reconcileReversal(ReversalEntry entry, Deadline d) throws Exception {
        var row = contract(entry.intent(), entry.revision(), d);
        var workflow = CommerceEngine.workflow(row);
        if (workflow.getPaymentRevision() != entry.revision()) {
            return; // 合同已记到更新的修订号：这条待办过时了，商城下一轮给新的
        }
        receipt("/internal/reversals/receipt", entry.intent(), row, officialReversalState(row, workflow),
            Map.of("revision", entry.revision()), d);
    }

    private void deliverIntent(DeliveryEntry entry, Deadline d) throws Exception {
        var row = contract(entry.intent(), entry.paymentRevision(), d);
        receipt("/internal/deliveries/receipt", entry.intent(), row,
            officialDeliveryState(row, CommerceEngine.workflow(row)), Map.of(), d);
    }

    /** 把合同的结论回报商城；还没有结论（空串）就不报。proof 是合同 workflow 的摘要。 */
    private void receipt(String path, JsonNode intent, TradeCommerceRow row, String state, Map<String, Object> extra, Deadline d)
        throws Exception {
        if (state.isEmpty())
            return;
        var body = new HashMap<String, Object>(extra);
        body.put("orderId", intent.path("orderId").asText());
        body.put("tradeOrderId", Long.toUnsignedString(row.getCommerceId()));
        body.put("state", state);
        body.put("proof", HexFormat.of().formatHex(CommerceEngine.sha(row.getWorkflowProto().toByteArray()).toByteArray()));
        call("delivery", "trade", "POST", path, body, d);
    }

    @Override
    @jakarta.annotation.PreDestroy
    public void close() {
        http.close();
    }
}
