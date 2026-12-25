package com.game.trade.commerce;

import static com.game.trade.commerce.CommerceRules.*;
import static com.game.trade.commerce.RmbConsignmentClient.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.game.api.proto.PlayerTradeCommand;
import com.game.api.proto.PlayerTradeReply;
import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.proto.trade.*;
import com.game.table.LoginErrorTip;
import com.game.trade.store.pb.TradeCommerceRow;
import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 一个持久合同贯穿托管、角色冻结、商城、资产腿和原请求过户；所有网络调用均在SQL事务外。 */
public final class RmbConsignmentService {
    private static final Logger log = LoggerFactory.getLogger(RmbConsignmentService.class);
    /** 挂单期限：到点还没扣到资产、没冻住角色就撤掉。这时还没进商城，不牵涉别人的钱。 */
    private static final long ESCROW_LIMIT_MS = 15 * 60_000L;
    private static final long SLOT_CHECK_MS = 500;
    /**
     * 收卖家撤单的阶段，都在买家付款之前。没列出的一律拒绝：在交付、在退款、转了人工的合同
     * 状态一旦被撤单改走，退款回执和人工处置都找不到它，钱和资产从此没有出口。
     */
    private static final Set<String> CANCELLABLE = Set.of("rmb_escrow", "rmb_freeze", "rmb_confirm", "rmb_register", "rmb_open");
    private static final Set<String> RETURNING = Set.of("rmb_return", "rmb_character_return", "rmb_return_receipt");
    /** 重试也不会自己变好的过户拒绝：买家满位、注销中或账号已不在，或者冻结已经撤了。 */
    private static final Set<String> TRANSFER_REJECTED = Set.of("FULL", "CONFLICT", "NOT_FOUND");
    public static final Set<String> METHODS = Set.of("CreateRmbConsignment", "GetRmbConsignment", "ListRmbConsignments",
        "BuyRmbConsignment", "CancelRmbConsignment", "GetRmbOrder", "ListRmbOrders", "CancelRmbOrder",
        "ListSellerIncomes", "CreateWithdrawal", "GetWithdrawal");
    /** 全服可见寄售标题的内容安全闸（在数据库事务外调用；返回 0 放行，非 0 返回拒绝 tip 码）。 */
    @FunctionalInterface
    public interface TextGuard {
        TextGuard ALLOW = (playerId, account, title, deadline) -> 0;

        int checkTradeTitle(long playerId, String account, String title, Deadline deadline);
    }

    private final CommerceEngine e;
    private final RmbConsignmentClient mall;
    private final PlayerTradeClient players;
    private final Set<Integer> currencies;
    private final TextGuard textGuard;
    private final SellerCreditService.RoleOwnershipLookup ownership;
    // 仅由唯一 CommerceRuntime 驱动；失败项尝试后前移，表尾绕回，绝不让前20离线合同饿死第21单。
    private String deliveryCursor = "", returnCursor = "";
    public RmbConsignmentService(CommerceEngine e, RmbConsignmentClient mall, PlayerTradeClient players, Set<Integer> currencies) {
        this(e, mall, players, currencies, TextGuard.ALLOW, null);
    }
    public RmbConsignmentService(CommerceEngine e, RmbConsignmentClient mall, PlayerTradeClient players,
                                 Set<Integer> currencies, TextGuard textGuard) {
        this(e, mall, players, currencies, textGuard, null);
    }
    public RmbConsignmentService(CommerceEngine e, RmbConsignmentClient mall, PlayerTradeClient players,
                                 Set<Integer> currencies, TextGuard textGuard,
                                 SellerCreditService.RoleOwnershipLookup ownership) {
        this.e = e; this.mall = mall; this.players = players;
        this.currencies = currencies == null ? Set.of(0) : Set.copyOf(currencies);
        if (this.currencies.stream().anyMatch(c -> c != 0 && c != 1)) throw new IllegalArgumentException("绑定货币禁止交易");
        this.textGuard = textGuard == null ? TextGuard.ALLOW : textGuard;
        this.ownership = ownership;
    }
    private PlayerTradeReply profile(long player, String account, Deadline d) throws Exception {
        if (player == 0 || account == null || account.isEmpty()) throw new Refusal(INVALID);
        var result = players.execute(PlayerTradeCommand.newBuilder().setOperation(PlayerTradeCommand.Operation.PROFILE)
            .setPlayerId(player).setSellerAccount(account), d);
        if (!result.getCode().equals("OK") || result.getOwnerRevision() <= 0 || result.getHomeZone() == 0)
            throw new Refusal(CONFLICT);
        return result;
    }
    public Message client(String method, SessionContext session, Message in, Deadline d) throws Exception {
        long me = session.getPlayerId(); String account = session.getAccount();
        var actor = profile(me, account, d);
        if (session.getOwnerRevision() <= 0 || actor.getOwnerRevision() != session.getOwnerRevision()) throw new Refusal(CONFLICT);
        return switch (method) {
            case "CreateRmbConsignment" -> answer(create(session, (CreateRmbConsignmentRequest) in, d));
            case "GetRmbConsignment" -> {
                long id = ((GetRmbConsignmentRequest) in).getListingId(); var local = e.store.get(id);
                var terms = local == null || local.getKind() != 6 ? null : CommerceEngine.workflow(local).getRmb();
                if (terms == null || terms.hasRegisteredListing())
                    yield RmbConsignmentResponse.newBuilder().setListing(listing(mall.get(id, d)))
                        .setServerNowMs(e.clock.getAsLong()).build();
                if (!terms.getSellerAccount().equals(account)) throw new Refusal(MISSING); // 还没上架，只给卖家自己看
                yield answer(local);
            }
            case "ListRmbConsignments" -> {
                var input = (ListRmbConsignmentsRequest) in;
                var out = ListRmbConsignmentsResponse.newBuilder().setServerNowMs(e.clock.getAsLong());
                for (var item : array(mall.call("list", Map.of("afterListingId", input.getCursor(), "limit",
                        CommerceClientService.limit(input.getLimit(), 100)), d), "listings")) {
                    var value = listing(item); out.addListings(value).setNextCursor(Long.toUnsignedString(value.getListingId()));
                }
                yield out.build();
            }
            case "BuyRmbConsignment" -> {
                var input = (BuyRmbConsignmentRequest) in;
                checkBuyerSlot(input.getListingId(), account, d);
                yield orderAnswer(order(mall.call("buy", Map.of("listingId", Long.toUnsignedString(input.getListingId()),
                    "buyerPlayerId", Long.toUnsignedString(me), "buyerAccount", account, "requestId", input.getClientRequestId(),
                    "buyerOwnerRevision",Long.toUnsignedString(session.getOwnerRevision())), d)));
            }
            case "CancelRmbConsignment" -> {
                long id = ((CancelRmbConsignmentRequest) in).getListingId();
                requestCancel(id, account, d);
                yield RmbConsignmentResponse.newBuilder().setServerNowMs(e.clock.getAsLong()).setListing(RmbConsignmentView
                    .newBuilder().setListingId(id).setState("CANCEL_PENDING").setPhase("CANCEL_PENDING")).build();
            }
            case "GetRmbOrder", "CancelRmbOrder" -> {
                String orderId = method.equals("GetRmbOrder") ? ((GetCommerceOrderRequest) in).getOrderId()
                    : ((CancelCommerceOrderRequest) in).getOrderId();
                yield orderAnswer(order(mall.call(method.equals("GetRmbOrder") ? "orders/get" : "orders/cancel",
                    Map.of("account", account, "orderId", orderId), d)));
            }
            case "ListRmbOrders" -> {
                var input = (ListCommerceOrdersRequest) in;
                var out = ListCommerceOrdersResponse.newBuilder().setServerNowMs(e.clock.getAsLong());
                for (var item : array(mall.call("orders/list", Map.of("account", account, "afterOrderId", input.getCursor(),
                        "limit", CommerceClientService.limit(input.getLimit(), 100)), d), "")) {
                    var value = order(item); out.addOrders(value).setNextCursor(value.getOrderId());
                }
                yield out.build();
            }
            case "ListSellerIncomes" -> {
                var input = (ListSellerIncomesRequest) in;
                var out = ListSellerIncomesResponse.newBuilder().setServerNowMs(e.clock.getAsLong());
                for (var item : array(mall.call("incomes", Map.of("account", account, "afterOrderId", input.getCursor(),
                        "limit", CommerceClientService.limit(input.getLimit(), 100)), d), "incomes")) {
                    var parsed = income(item);
                    out.addIncomes(parsed).setNextCursor(parsed.getOrderId());
                }
                yield out.build();
            }
            case "CreateWithdrawal" -> {
                var input = (CreateWithdrawalRequest) in;
                yield WithdrawalResponse.newBuilder().setWithdrawal(withdrawal(mall.call("withdrawals/create",
                    Map.of("account", account, "requestId", input.getClientRequestId(), "amountFen", input.getAmountFen()), d))).build();
            }
            case "GetWithdrawal" -> WithdrawalResponse.newBuilder().setWithdrawal(withdrawal(mall.call("withdrawals/get",
                Map.of("account", account, "withdrawalId", ((GetWithdrawalRequest) in).getWithdrawalId()), d))).build();
            default -> throw new Refusal(INVALID);
        };
    }
    /** 撤单只登记请求，由后台去商城撤：买家可能正在付款，谁先谁后由商城裁决。还没扣到的资产当场截止。 */
    private void requestCancel(long id, String account, Deadline d) throws SQLException {
        e.store.transaction(d, c -> {
            var row = e.store.lock(c, id);
            if (row == null || row.getKind() != 6) throw new Refusal(MISSING);
            var w = CommerceEngine.workflow(row);
            if (!w.getRmb().getSellerAccount().equals(account)) throw new Refusal(MISSING);
            // 撤完了或已经在还，再撤一次只是重复请求。在还的一个字都不能再改：退回凭证是整份合同的摘要，商城只认第一次收到的那个
            if (row.getStatus() == CANCELLED || RETURNING.contains(w.getStage())) return null;
            if (!CANCELLABLE.contains(w.getStage())) throw new Refusal(CONFLICT);
            e.store.expireDebits(c, id, CommerceStore.sqlNow(c));
            e.store.save(c, row.toBuilder().setStatus(CANCEL_PENDING).setUpdatedMs(e.clock.getAsLong())
                .setWorkflowProto(w.setCancelRequested(true).build().toByteString()));
            return null;
        });
    }
    /** 买的是角色而账号已满就不让付款。只是先挡一下：拿不准就放行，付款之后满了由交付走退款。 */
    private void checkBuyerSlot(long listingId, String account, Deadline d) throws InterruptedException {
        boolean full = false;
        try {
            var row = e.store.get(listingId);
            full = row != null && row.getKind() == 6 && buyerAccountFull(CommerceEngine.workflow(row).getRmb(), account,
                d.earlierOf(Deadline.after(SLOT_CHECK_MS)));
        } catch (InterruptedException stopped) {
            throw stopped;
        } catch (Exception unknown) {
            log.info("buyer role slot check skipped listing_id={}", Long.toUnsignedString(listingId), unknown);
        }
        if (full) throw new Refusal(LoginErrorTip.login_error.kLoginAccountPlayerFull_VALUE);
    }
    /** 只有角色寄售才占买家的名额；算数的判定在过户那一步。 */
    private boolean buyerAccountFull(TradeRmbConsignmentWorkflowOrBuilder terms, String account, Deadline d) throws Exception {
        if (terms.getCharacterPlayerId() == 0) return false;
        var reply = players.execute(PlayerTradeCommand.newBuilder().setOperation(PlayerTradeCommand.Operation.ROLE_SLOT)
            .setBuyerAccount(account), d);
        requireRole(reply);
        return reply.getState().equals("FULL");
    }
    private TradeCommerceRow create(SessionContext session, CreateRmbConsignmentRequest input, Deadline d) throws Exception {
        long me = session.getPlayerId(), actorRevision = session.getOwnerRevision();
        String account = session.getAccount();
        if (input.getClientRequestId().length() < 8 || input.getClientRequestId().length() > 80
                || input.getPriceFen() <= 0 || input.getPriceFen() > 9_000_000_000_000_000L
                || input.getTitle().isBlank() || input.getTitle().length() > 128) throw new Refusal(INVALID);
        // 寄售标题全服可见：在数据库事务与角色档案查询之前先走内容安全 fail-closed 审核
        int titleTip;
        try {
            titleTip = textGuard.checkTradeTitle(me, account, input.getTitle(), d);
        } catch (RuntimeException unavailable) {
            throw new Refusal(TEXT_CHECK_UNAVAILABLE);
        }
        if (titleTip != 0) throw new Refusal(titleTip);
        String key = CommerceEngine.key("rmb", me, input.getClientRequestId() + ":" + Long.toUnsignedString(actorRevision)
            + ":" + HexFormat.of().formatHex(CommerceEngine.sha(account.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toByteArray()));
        boolean character = input.getCharacterPlayerId() != 0;
        var selection = input.getAssets();
        String kind;
        if (character) {
            if (!selection.equals(TradeAssetSelection.getDefaultInstance())) throw new Refusal(INVALID);
            kind = "CHARACTER";
        } else {
            int categories = (selection.getItemsCount() + selection.getItemUuidsCount() > 0 ? 1 : 0)
                + (selection.getPetId() != 0 ? 1 : 0) + (selection.getCurrencyAmount() != 0 ? 1 : 0);
            if (categories != 1) throw new Refusal(INVALID);
            new Policy(e.policy.items(), e.policy.pets(), currencies, e.policy.instances(), e.policy.markets()).selection(selection);
            kind = selection.getPetId() != 0 ? "PET" : selection.getCurrencyAmount() > 0 ? "CURRENCY" : "ITEMS";
        }
        long owner = character ? input.getCharacterPlayerId() : me;
        var identity = profile(owner, account, d);
        String designatedBuyerAccount = "";
        long targetId = input.getDesignatedBuyerPlayerId();
        if (targetId != 0) {
            if (targetId == me) throw new Refusal(SELF);
            if (ownership == null) throw new Refusal(INVALID);
            var targetOwned = ownership.lookup(targetId);
            if (targetOwned == null || targetOwned.account() == null || targetOwned.account().isBlank())
                throw new Refusal(INVALID);
            if (targetOwned.account().equals(account)) throw new Refusal(SELF);
            designatedBuyerAccount = targetOwned.account();
        }
        if (e.credits() != null) // 登记不上就不建单，不然换了人的店铺能带着旧信用继续挂货
            e.credits().recordSession(session, new SellerCreditService.Seller(owner, account, identity.getOwnerRevision()), false, d);
        var rmb = TradeRmbConsignmentWorkflow.newBuilder().setSellerAccount(account)
            .setSellerOwnerRevision(identity.getOwnerRevision()).setCharacterPlayerId(input.getCharacterPlayerId())
            .setMarketZone(identity.getHomeZone()).setAssetKind(kind).setTitle(input.getTitle()).setPriceFen(input.getPriceFen())
            .setClientRequestId(input.getClientRequestId()).setDesignatedBuyerAccount(designatedBuyerAccount);
        // 摘要绑定完整客户端原件及本次可信account/revision/zone；新账号世代不能复用旧角色的请求键。
        byte[] originalInput = CommerceEngine.deterministic(input), trustedIdentity = CommerceEngine.deterministic(rmb.build());
        ByteString digest = CommerceEngine.sha(java.nio.ByteBuffer.allocate(4 + originalInput.length + trustedIdentity.length)
            .putInt(originalInput.length).put(originalInput).put(trustedIdentity).array());
        var prior = e.store.byRequest(key);
        if (prior != null) return replay(prior, account, digest);
        long now = e.clock.getAsLong(); long id = e.ids.getAsLong();
        rmb.setEscrowReference(Long.toUnsignedString(id));
        var workflow = TradeCommerceWorkflow.newBuilder().setSellerAssets(selection).setRmb(rmb)
            .setStage(character ? "rmb_freeze" : "rmb_escrow");
        var row = TradeCommerceRow.newBuilder().setCommerceId(id).setRequestKey(key).setRequestDigest(digest).setKind(6)
            .setStatus(ESCROWING).setSellerPlayerId(owner).setUnitPrice(input.getPriceFen()).setVersion(1)
            .setExpiresMs(now + ESCROW_LIMIT_MS).setCreatedMs(now).setUpdatedMs(now).setWorkflowProto(workflow.build().toByteString()).build();
        var limit = e.listingLimitCheck(row);
        try {
            return e.store.transaction(d, c -> {
                CommerceStore.lockAssetOwners(c, me, owner);
                lockIdentity(c, me, account, actorRevision);
                lockIdentity(c, owner, account, identity.getOwnerRevision());
                limit.verify(c, now);
                CommerceStore.insert(c, "trade_commerce", row); return row;
            });
        } catch (SQLException failure) {
            var existing = e.store.byRequest(key); if (existing != null) return replay(existing, account, digest);
            throw failure;
        }
    }
    private static TradeCommerceRow replay(TradeCommerceRow row, String account, ByteString digest) throws SQLException {
        if (row.getKind() != 6 || !row.getRequestDigest().equals(digest)
                || !CommerceEngine.workflow(row).getRmb().getSellerAccount().equals(account)) throw new Refusal(REQUEST_CONFLICT);
        return row;
    }
    static long lockIdentity(Connection c, long player, String account, long revision) throws SQLException {
        com.game.common.player.PlayerSessionAuthority.lock(c, player, account, revision, 2);
        return revision;
    }
    private static CommerceOrderResponse orderAnswer(CommerceOrderView order) {
        return CommerceOrderResponse.newBuilder().setOrder(order).setServerNowMs(System.currentTimeMillis()).build();
    }
    RmbConsignmentResponse answer(TradeCommerceRow row) throws SQLException {
        var w = CommerceEngine.workflow(row); var terms = w.getRmb();
        RmbConsignmentView view = terms.hasRegisteredListing() ? terms.getRegisteredListing()
            : RmbConsignmentView.newBuilder().setListingId(row.getCommerceId()).setSellerPlayerId(row.getSellerPlayerId())
                .setMarketZone(terms.getMarketZone()).setAssetKind(terms.getAssetKind()).setTitle(terms.getTitle())
                .setPriceFen(terms.getPriceFen()).setState(clientState(row.getStatus()))
                .setPhase(clientPhase(w.getStage())).setDesignatedOnly(!terms.getDesignatedBuyerAccount().isEmpty()).build();
        return RmbConsignmentResponse.newBuilder().setListing(view).setServerNowMs(e.clock.getAsLong()).build();
    }
    private static String clientState(int status) {
        return switch (status) {
            case CANCEL_PENDING -> "CANCEL_PENDING";
            case CANCELLED -> "RETURNED";
            case SETTLED -> "SOLD";
            case MANUAL -> "MANUAL";
            default -> "ESCROWING";
        };
    }
    /** 客户端按两版共用的阶段名取文案；这里只会出现商城还没登记的合同，内部分得更细的阶段并回去。 */
    private static String clientPhase(String stage) {
        return switch (stage) {
            case "rmb_freeze", "rmb_confirm" -> "rmb_freezing";
            case "rmb_register" -> "rmb_registering";
            case "rmb_character_return", "rmb_return_receipt" -> "rmb_return";
            case "done" -> "rmb_returned";
            default -> stage;
        };
    }
    private void edit(TradeCommerceRow observed, Deadline d,
                      BiConsumer<TradeCommerceRow.Builder, TradeCommerceWorkflow.Builder> update) throws SQLException {
        e.store.transaction(d, c -> {
            var current = e.store.lock(c, observed.getCommerceId());
            if (current == null || current.getVersion() != observed.getVersion()) return null;
            var row = current.toBuilder(); var workflow = CommerceEngine.workflow(current);
            update.accept(row, workflow); row.setWorkflowProto(workflow.build().toByteString()).setUpdatedMs(e.clock.getAsLong());
            e.store.save(c, row); return null;
        });
    }
    private PlayerTradeReply role(TradeCommerceRow row, PlayerTradeCommand.Operation operation, Deadline d) throws Exception {
        var rmb = CommerceEngine.workflow(row).getRmb();
        return players.execute(PlayerTradeCommand.newBuilder().setOperation(operation).setListingId(row.getCommerceId())
            .setPlayerId(rmb.getCharacterPlayerId()).setSellerAccount(rmb.getSellerAccount())
            .setBuyerAccount(operation == PlayerTradeCommand.Operation.TRANSFER ? rmb.getBuyerAccount() : "")
            .setOwnerRevision(rmb.getSellerOwnerRevision()).setTxId(operation == PlayerTradeCommand.Operation.TRANSFER ? rmb.getTransferTxId() : 0), d);
    }
    /** 由唯一 CommerceRuntime 工作线程推进；每一步网络失败只保留原持久身份，不重建订单或seq。 */
    void advance(TradeCommerceRow row, Deadline d) throws Exception {
        e.advance(row, d); row = e.store.get(row.getCommerceId());
        var w = CommerceEngine.workflow(row); var rmb = w.getRmb();
        boolean character = rmb.getCharacterPlayerId() != 0;
        boolean freezing = w.getStage().equals("rmb_freeze") || w.getStage().equals("rmb_confirm");
        if (freezing && (w.getCancelRequested() || row.getExpiresMs() != 0 && row.getExpiresMs() <= e.clock.getAsLong())) {
            // 撤单可以先于冻结到达目录，迟到的冻结只会拿到已撤的原收据；角色的挂起一直清不掉的，到期同样从这里出去
            releaseRole(row, d);
            finish(row, CANCELLED, d);
        } else if (w.getStage().equals("rmb_freeze")) {
            var reply = role(row, PlayerTradeCommand.Operation.BEGIN, d); requireRole(reply);
            switch (reply.getState()) {
                case "UNLOCKED" -> finish(row, CANCELLED, d);
                case "TRANSFERRED" -> throw new CommerceEngine.CorruptContract("consignment not listed yet, but its role was already transferred");
                default -> edit(row, d, (r, next) -> next.setStage("rmb_confirm").getRmbBuilder().setFreezeReceipt(reply.toByteString()));
            }
        } else if (w.getStage().equals("rmb_confirm")) {
            var reply = role(row, PlayerTradeCommand.Operation.CONFIRM, d); requireRole(reply);
            if (!reply.getState().equals("FROZEN")) throw new IllegalStateException("role is not frozen yet");
            edit(row, d, (r, next) -> next.setStage("rmb_register").getRmbBuilder()
                .setEscrowProof(HexFormat.of().formatHex(CommerceEngine.sha(rmb.getFreezeReceipt().toByteArray()).toByteArray())));
        } else if (w.getStage().equals("rmb_register")) {
            // 该阶段可能已经跨过 Mall 提交点；即使同时撤单也必须重放原注册，再由 Mall 登记撤单。
            // 禁止把 HTTP 未知误认为“尚未上架”，否则一份资产会同时可买又已退回卖家。
            String proof = rmb.getEscrowProof();
            if (proof.isEmpty()) {
                var debit = leg(w, "seller_debit");
                if (!applied(debit)) throw new IllegalStateException("商城注册缺少真实托管");
                proof = HexFormat.of().formatHex(CommerceEngine.sha(CommerceEngine.deterministic(debit.build())).toByteArray());
                String original = proof; edit(row, d, (r, next) -> next.getRmbBuilder().setEscrowProof(original));
                return;
            }
            Map<String,Object> registration = new LinkedHashMap<>();
            registration.put("listingId", Long.toUnsignedString(row.getCommerceId()));
            registration.put("sellerPlayerId", Long.toUnsignedString(row.getSellerPlayerId())); registration.put("sellerAccount", rmb.getSellerAccount());
            registration.put("marketZone", Integer.toUnsignedLong(rmb.getMarketZone())); registration.put("assetKind", rmb.getAssetKind());
            registration.put("assetCurrencyType", rmb.getAssetKind().equals("CURRENCY") ? w.getSellerAssets().getCurrencyType() : null);
            registration.put("escrowReference", rmb.getEscrowReference()); registration.put("escrowProof", proof);
            registration.put("priceFen", rmb.getPriceFen()); registration.put("title", rmb.getTitle());
            if (!rmb.getDesignatedBuyerAccount().isEmpty()) {
                registration.put("designatedBuyerAccount", rmb.getDesignatedBuyerAccount());
            }
            var accepted = listing(mall.call("register", registration, d));
            if (accepted.getListingId() != row.getCommerceId() || accepted.getSellerPlayerId() != row.getSellerPlayerId()
                    || accepted.getPriceFen() != rmb.getPriceFen() || !accepted.getAssetKind().equals(rmb.getAssetKind()))
                throw new SecurityException("商城注册回执与原托管不符");
            edit(row, d, (r, next) -> { next.getRmbBuilder().setRegisteredListing(accepted); next.setStage("rmb_open");
                r.setStatus(next.getCancelRequested() ? CANCEL_PENDING : WAITING); });
        } else if (w.getStage().equals("rmb_open") && w.getCancelRequested()) {
            try {
                var cancellation = listing(mall.call("cancel", Map.of("listingId", Long.toUnsignedString(row.getCommerceId()),
                    "sellerAccount", rmb.getSellerAccount()), d));
                if (!Set.of("RETURNING", "RETURNED").contains(cancellation.getState()))
                    throw new IllegalStateException("商城尚未登记原寄售撤单");
                edit(row, d, (r, next) -> { next.setStage(character ? "rmb_character_return" : "rmb_return");
                    r.setStatus(CANCEL_PENDING); });
            } catch (OfficialMallClient.HttpFailure failure) {
                if (failure.status() != 409) throw failure;
                // 有人下了单：撤单请求留着，30 秒后再试。他付成了，交付意图会来，由它清掉请求；没付成，商城放回在售就能撤了
            }
        } else if (w.getStage().equals("rmb_transfer")) {
            var receipt = role(row, PlayerTradeCommand.Operation.TRANSFER, d);
            if (TRANSFER_REJECTED.contains(receipt.getCode())) refundTransfer(row, receipt.getCode(), d);
            else settleTransfer(row, receipt, d);
        } else if (w.getStage().equals("rmb_character_return")) {
            releaseRole(row, d);
            edit(row, d, (r, next) -> next.setStage("rmb_return_receipt"));
        } else if (w.getStage().equals("rmb_receipt") || w.getStage().equals("rmb_refund")) {
            mall.httpReceipt(rmb.getMallOrderId(), row.getCommerceId(), CommerceEngine.sha(CommerceEngine.deterministic(w.build())),
                w.getStage().equals("rmb_receipt") ? "DELIVERED" : "REFUND_PENDING", d);
            if (w.getStage().equals("rmb_receipt")) finish(row, SETTLED, d);
            else edit(row, d, (r, next) -> { next.setStage(character ? "rmb_character_return" : "rmb_return"); r.setStatus(CANCEL_PENDING); });
        } else if (w.getStage().equals("rmb_return_receipt")) {
            if (rmb.hasRegisteredListing()) mall.call("returns/receipt", Map.of("listingId", Long.toUnsignedString(row.getCommerceId()),
                "escrowReference", rmb.getEscrowReference(), "escrowProof", rmb.getEscrowProof(), "returnProof",
                HexFormat.of().formatHex(CommerceEngine.sha(CommerceEngine.deterministic(w.build())).toByteArray())), d);
            finish(row, CANCELLED, d);
        }
    }
    private void settleTransfer(TradeCommerceRow row, PlayerTradeReply receipt, Deadline d) throws SQLException {
        requireRole(receipt);
        var rmb = CommerceEngine.workflow(row).getRmb();
        if (!receipt.getState().equals("TRANSFERRED") || receipt.getOwnerRevision() != rmb.getSellerOwnerRevision() + 1)
            throw new SecurityException("角色过户回执不符");
        transferred(row, new SellerCreditService.Seller(rmb.getCharacterPlayerId(), rmb.getBuyerAccount(), receipt.getOwnerRevision()), d);
    }
    /**
     * 过户走不下去的出口；没有它，买家的钱和卖家的角色两头都卡住。退款不可逆，不能退了款过户又成了（超时的上一次调用可能还在途），
     * 所以先撤冻结：它和过户抢同一行锁，撤成了过户就再也提交不了，这时才落退款。
     * 撤不掉多半是过户其实已经提交，用原事务号重放拿回执，照常完成；重放还是被拒就是别的冲突，不退款，隔几分钟再看。
     */
    private void refundTransfer(TradeCommerceRow row, String rejectedBy, Deadline d) throws Exception {
        var released = role(row, PlayerTradeCommand.Operation.CANCEL, d);
        if (released.getCode().equals("CONFLICT") || released.getState().equals("TRANSFERRED")) {
            var replay = role(row, PlayerTradeCommand.Operation.TRANSFER, d);
            if (TRANSFER_REJECTED.contains(replay.getCode())) throw new Refusal(CONFLICT);
            settleTransfer(row, replay, d);
            return;
        }
        requireRole(released);
        if (!released.getState().equals("UNLOCKED")) throw new IllegalStateException("role freeze is not released yet");
        log.info("role transfer cannot finish, refunding the buyer commerce_id={} rejected_by={}",
            Long.toUnsignedString(row.getCommerceId()), rejectedBy);
        edit(row, d, (r, next) -> { next.setStage("rmb_refund"); r.setStatus(8); });
    }
    /** 撤掉角色冻结。原写者还没排空时目录只记下撤单，下一轮再来；已经过了户的还不回去，隔几分钟再看。 */
    private void releaseRole(TradeCommerceRow row, Deadline d) throws Exception {
        var reply = role(row, PlayerTradeCommand.Operation.CANCEL, d); requireRole(reply);
        if (!reply.getState().equals("UNLOCKED")) throw new Refusal(CONFLICT);
    }
    private static void requireRole(PlayerTradeReply reply) {
        if (reply.getCode().equals("OK")) return;
        if (reply.getCode().equals("CONFLICT")) throw new Refusal(CONFLICT); // 归属或冻结对不上不会很快变好，隔几分钟再看
        throw new IllegalStateException("role directory cannot finish yet: " + reply.getCode());
    }
    /** 原意图摘要只含 intent；分页包装不进入合同。每轮限20，未知保留原 seq/tx。 */
    void poll(Deadline d) throws Exception {
        Exception first = null;
        var deliveries = OfficialMallClient.deliveryPage(mall.call("deliveries/poll",
            Map.of("limit", 20, "cursor", deliveryCursor), d), deliveryCursor);
        if (deliveries.isEmpty()) deliveryCursor = "";
        for (var entry : deliveries) {
            if (d.remainingMillis() < 400) break;
            try { bindDelivery(entry.intent(), d); }
            catch (Exception unknown) { if (first == null) first = unknown; else first.addSuppressed(unknown); }
            deliveryCursor = entry.cursor();
            if (Thread.currentThread().isInterrupted()) break;
        }
        if (d.remainingMillis() >= 400 && !Thread.currentThread().isInterrupted()) {
            var entries = array(mall.call("returns/poll", Map.of("limit", 20, "cursor", returnCursor), d), "entries");
            if (entries.size() > 20) throw new IllegalStateException("商城返还页越界");
            String previous = returnCursor; var seen = new HashSet<String>();
            // 整页先验证扫描包装，再做任何副作用。
            for (var entry : entries) {
                String id = text(entry.path("intent"), "listingId"), cursor = text(entry, "cursor");
                CommerceClientService.id(id);
                if (!seen.add(id)) throw new IllegalStateException("商城返还重复商品");
                if (!cursor.isEmpty()) {
                    String[] next = returnKey(cursor), old = previous.isEmpty() ? null : returnKey(previous);
                    if (!next[1].equals(id) || next[1].compareTo(next[2]) > 0 || old != null
                        && (!next[2].equals(old[2]) || next[1].compareTo(old[1]) <= 0))
                        throw new IllegalStateException("商城返还游标乱序");
                } else if (entry != entries.get(entries.size() - 1)) throw new IllegalStateException("商城返还页提前绕回");
                previous = cursor;
            }
            if (entries.isEmpty()) returnCursor = "";
            for (var entry : entries) {
                if (d.remainingMillis() < 400) break;
                try { bindReturn(entry.get("intent"), d); }
                catch (Exception unknown) { if (first == null) first = unknown; else first.addSuppressed(unknown); }
                returnCursor = text(entry, "cursor");
                if (Thread.currentThread().isInterrupted()) break;
            }
        }
        if (first != null) throw first;
    }
    private static String[] returnKey(String cursor) {
        String[] parts = cursor.split(":", -1);
        if (parts.length != 3 || !parts[0].equals("r1")) throw new IllegalStateException("返还游标格式非法");
        CommerceClientService.id(parts[1]); CommerceClientService.id(parts[2]); return parts;
    }
    private void verifyEscrow(JsonNode intent, TradeCommerceRow row, TradeRmbConsignmentWorkflow original) {
        if (!text(intent,"escrowReference").equals(original.getEscrowReference())
            || !text(intent,"escrowProof").equals(original.getEscrowProof()) || !original.hasRegisteredListing()
            || CommerceClientService.id(text(intent,"listingId")) != row.getCommerceId())
            throw new SecurityException("商城托管原件不符");
    }
    private void bindDelivery(JsonNode intent, Deadline d) throws Exception {
        long id = CommerceClientService.id(text(intent,"listingId"));
        long buyer = CommerceClientService.id(text(intent,"buyerPlayerId"));
        long originalRevision = CommerceClientService.id(text(intent,"buyerOwnerRevision"));
        String account = text(intent,"buyerAccount"), order = text(intent,"orderId");
        var digest = CommerceEngine.sha(intent.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var observed = e.store.get(id); if (observed == null || observed.getKind() != 6) throw new Refusal(MISSING);
        var terms = CommerceEngine.workflow(observed).getRmb();
        // 绑过的意图不再看名额：过户那一步自己会判，满了走 refundTransfer
        boolean buyerFull = terms.getMallOrderId().isEmpty() && buyerAccountFull(terms, account, d);
        long txId = e.ids.getAsLong();
        var bound = e.store.transaction(d, c -> {
            boolean refund = buyerFull;
            try { com.game.common.player.PlayerSessionAuthority.lock(c,buyer,account,originalRevision,2); }
            catch (SecurityException ownershipChanged) { refund = true; }
            var row = e.store.lock(c, id); if (row == null || row.getKind() != 6) throw new Refusal(MISSING);
            var w = CommerceEngine.workflow(row); var original = w.getRmb(); verifyEscrow(intent, row, original);
            if (number(intent,"amountFen") != original.getPriceFen()) throw new SecurityException("商城金额与原托管不符");
            if (!original.getMallOrderId().isEmpty()) {
                if (!original.getMallOrderId().equals(order) || !original.getBuyerAccount().equals(account)
                    || row.getBuyerPlayerId() != buyer || original.getBuyerOwnerRevision() != originalRevision
                    || !original.getDeliveryDigest().equals(digest))
                    throw new SecurityException("商城交付原请求发生变化");
                return row;
            }
            if (!w.getStage().equals("rmb_open")) throw new Refusal(CONFLICT);
            // 买卖同账号的，商城下单时就该拒；真到了这里也只能把钱退回去，不能把托管发给卖家自己的另一个角色
            refund |= original.getSellerAccount().equals(account);
            w.getRmbBuilder().setMallOrderId(order).setBuyerAccount(account).setBuyerOwnerRevision(originalRevision)
                .setDeliveryDigest(digest).setTransferTxId(txId);
            w.setStage(refund ? "rmb_refund" : original.getCharacterPlayerId() != 0 ? "rmb_transfer" : "rmb_deliver")
                .setCancelRequested(false); // 钱已经收了，商城的裁决是买家先到
            return e.store.save(c, row.toBuilder().setBuyerPlayerId(buyer).setStatus(refund ? 8 : DELIVERING)
                .setUpdatedMs(e.clock.getAsLong()).setWorkflowProto(w.build().toByteString()));
        });
        // 转了人工也要告诉商城：它那边据此放开自己的人工处置，不然付了款的订单一直停在待交付。到账与退款由合同自己的阶段回报
        if (bound.getStatus() == MANUAL)
            mall.httpReceipt(order, id, CommerceEngine.sha(bound.getWorkflowProto().toByteArray()), "MANUAL", d);
    }
    private void bindReturn(JsonNode intent, Deadline d) throws Exception {
        long id = CommerceClientService.id(text(intent,"listingId"));
        var observed = e.store.get(id); if (observed == null || observed.getKind() != 6) throw new Refusal(MISSING);
        var original = CommerceEngine.workflow(observed).getRmb(); verifyEscrow(intent, observed, original);
        if (!text(intent,"sellerAccount").equals(original.getSellerAccount())
            || CommerceClientService.id(text(intent,"sellerPlayerId")) != observed.getSellerPlayerId())
            throw new SecurityException("返还原账号不符");
        String stage = CommerceEngine.workflow(observed).getStage();
        if (RETURNING.contains(stage)) return;
        if (!stage.equals("rmb_open") && !stage.equals("rmb_refund")) throw new Refusal(CONFLICT);
        edit(observed, d, (row, workflow) -> {
            workflow.setStage(original.getCharacterPlayerId() != 0 ? "rmb_character_return" : "rmb_return").setCancelRequested(true);
            row.setStatus(CANCEL_PENDING);
        });
    }
    /**
     * 角色已过户给买家：先抹掉前任用它写过的评价里的个人信息，再在推进阶段的同一笔事务里把店铺信用换成新主人的。
     * 任何一步没成就停在原阶段，下一轮用同一个过户事务号重放回执、接着做，不会结了案却留着前任的信用。
     */
    private void transferred(TradeCommerceRow observed, SellerCreditService.Seller newOwner, Deadline d) throws SQLException {
        var credits = e.credits();
        if (credits != null) credits.forgetFormerBuyer(newOwner.playerId(), newOwner.account(), d);
        e.store.transaction(d, c -> {
            boolean exists = CommerceStore.lockRoles(c, newOwner.playerId()).contains(newOwner.playerId()); // 锁序：先角色行，后合同行
            var current = e.store.lock(c, observed.getCommerceId());
            if (current == null || current.getVersion() != observed.getVersion()) return null;
            long now = e.clock.getAsLong();
            if (credits != null && exists) credits.onCharacterTransferredTx(c, newOwner, now);
            e.store.save(c, current.toBuilder().setUpdatedMs(now)
                .setWorkflowProto(CommerceEngine.workflow(current).setStage("rmb_receipt").build().toByteString()));
            return null;
        });
    }
    private void finish(TradeCommerceRow observed, int state, Deadline d) throws SQLException {
        long seller = observed.getSellerPlayerId();
        e.store.transaction(d, c -> {
            boolean sellerExists = CommerceStore.lockRoles(c, seller).contains(seller); // 锁序：先角色行，后合同行
            var current = e.store.lock(c, observed.getCommerceId());
            if (current == null || current.getVersion() != observed.getVersion()) return null;
            var w = CommerceEngine.workflow(current).setStage("done").build();
            long now = e.clock.getAsLong();
            e.store.markConsumed(c, current.getCommerceId());
            var saved = e.store.save(c, current.toBuilder().setStatus(state).setUpdatedMs(now).setWorkflowProto(w.toByteString()));
            // 卖家的角色已删就不记，也不能把清掉的信用档案写回来；合同照常结案。
            if (sellerExists) e.recordCompletedTrade(c, saved, w, now);
            return null;
        });
    }
}
