package com.game.gm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.game.api.LoginAdminService;
import com.game.api.MatchInternalService;
import com.game.api.RankAdminService;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.proto.common.base.ServiceCallAuth;
import com.game.proto.login.AccountDeletionResponse;
import com.game.proto.login.ResetAccountRealNameRequest;
import com.game.proto.login.ResetAccountRealNameResponse;
import com.game.proto.login.ScheduleAccountDeletionRequest;
import com.game.proto.match.ListStrandedFormationsRequest;
import com.game.proto.match.ListStrandedFormationsResponse;
import com.game.proto.match.ResolveStrandedFormationRequest;
import com.game.proto.match.ResolveStrandedFormationResponse;
import com.game.proto.match.StrandedFormationMode;
import com.game.proto.match.StrandedFormationVerdict;
import com.game.proto.player_inbox.GmSanctionPlayerRequest;
import com.game.proto.player_inbox.RevokeCosmeticGiftsRequest;
import com.game.proto.player_inbox.VoidPlayerInboxItemRequest;
import com.game.proto.rank.RankAdminResponse;
import com.game.proto.rank.RemoveRankEntryRequest;
import com.game.proto.trade.ListManualContractsRequest;
import com.game.proto.trade.ListManualContractsResponse;
import com.game.proto.trade.ManualContractMode;
import com.game.proto.trade.ManualContractVerdict;
import com.game.proto.trade.ResolveManualContractRequest;
import com.game.proto.trade.ResolveManualContractResponse;
import com.game.proto.trade.TradeCommerceRecord;
import com.game.table.CommonErrorTip;
import com.game.table.LoginErrorTip;
import com.game.table.PlayerInboxErrorTip;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import com.google.protobuf.util.JsonFormat;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 运维命令的下游调用：商城、交易、运营数据与收件箱走各自的 HTTP 管理口，账号、榜单与匹配走 Dubbo。
 *
 * <p>写命令带着双人复核的批准记录，请求号就是批准号，下游自己再核一遍。结局只有三种：执行了（返回下游回包）、被明确拒绝、
 * 结果未知（断线、超时、5xx、读不懂的回包）；后两种都以 {@link GmGamePort.CallFailure} 结束。
 */
public final class GmOpsDownstream {

    private static final Logger log = LoggerFactory.getLogger(GmOpsDownstream.class);
    /** 比交易服务自己的 10 秒期限长，比流水的 60 秒发送租约短。 */
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(12);
    private static final int MIN_SECRET_BYTES = 32;
    private static final int MAX_MESSAGE_CHARS = 1000;
    private static final String TRADE_CALLER = "ops-commerce";
    /** 下游明确说没执行的状态码；其余非 2xx 判不了写没写进去。 */
    private static final Set<Integer> REFUSED_STATUSES = Set.of(400, 401, 403, 404, 409, 413, 422);
    private static final JsonFormat.Printer PRINTER = JsonFormat.printer().alwaysPrintFieldsWithNoPresence();

    /** 各下游的管理密钥；签名密钥不足 32 字节或口令为空，那条通道就是关的。 */
    record Secrets(String mall, String inbox, String trade, String rank, String formation) {
    }

    private final ObjectMapper json;
    private final GmHttp http;
    private final String mallUrl;
    private final String mallSubject;
    private final String inboxUrl;
    private final String tradeUrl;
    private final String adminToken;
    private final long callBudgetMs;
    private final Secrets secrets;
    private final LoginAdminService login;
    private final RankAdminService rank;
    private final MatchInternalService match;

    /** @param login / rank / match 没开这条通道时为空 */
    GmOpsDownstream(ObjectMapper json, GmHttp http, GmAdminProperties properties, Secrets secrets,
                    LoginAdminService login, RankAdminService rank, MatchInternalService match) {
        this.json = json;
        this.http = http;
        boolean plainHttp = properties.allowInsecureInternalGateway();
        this.mallUrl = optionalBase("ops.mall-url", properties.ops().mallUrl(), plainHttp);
        this.mallSubject = properties.ops().mallSubject();
        this.inboxUrl = optionalBase("ops.inbox-url", properties.ops().inboxUrl(), plainHttp);
        this.tradeUrl = optionalBase("ops.trade-url", properties.ops().tradeUrl(), plainHttp);
        this.adminToken = properties.gatewayAdminKey();
        this.callBudgetMs = properties.callBudgetMs();
        this.secrets = secrets;
        this.login = login;
        this.rank = rank;
        this.match = match;
    }

    private static String optionalBase(String name, String url, boolean plainHttp) {
        return url.isEmpty() ? "" : GmHttp.base(name, url, plainHttp);
    }

    boolean enabled(String target) {
        return switch (target) {
            case "mall" -> !mallUrl.isEmpty() && strong(secrets.mall());
            case "trade" -> !tradeUrl.isEmpty() && strong(secrets.trade()) && !adminToken.isEmpty();
            case "account" -> login != null;
            case "data" -> !adminToken.isEmpty();
            case "inbox" -> !inboxUrl.isEmpty() && !secrets.inbox().isEmpty();
            case "rank" -> rank != null && strong(secrets.rank());
            case "match" -> match != null && strong(secrets.formation());
            default -> false;
        };
    }

    private static boolean strong(String secret) {
        return secret.getBytes(StandardCharsets.UTF_8).length >= MIN_SECRET_BYTES;
    }

    // ------------------------------------------------------------------ 命令

    /** 起草时核对：参数能按下游的定义解析；交易合同与滞留成局再演练一遍，不可执行就不建申请。 */
    void check(GmOpsCatalog.Command command, ObjectNode frozen) {
        prepare(command, frozen, false);
        String possible = switch (command.target()) {
            case "trade" -> ManualContractVerdict.MANUAL_CONTRACT_VERDICT_OK.name();
            case "match" -> StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_ELIGIBLE.name();
            default -> "";
        };
        if (possible.isEmpty()) {
            return;
        }
        ObjectNode plan = preview(command, frozen);
        if (!plan.path("verdict").asText().equals(possible)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "下游判定不可执行：" + plan.path("verdict").asText() + " " + plan.path("refusal").asText());
        }
    }

    /** 只读演练：不带批准记录，不进流水。 */
    ObjectNode preview(GmOpsCatalog.Command command, ObjectNode frozen) {
        return prepare(command, frozen, true).get();
    }

    ObjectNode execute(GmOpsCatalog.Command command, ObjectNode frozen) {
        return prepare(command, frozen, false).get();
    }

    /**
     * 把一条命令拼成下游请求。参数不合下游的定义在这里就以 INVALID_ARGUMENT 拒绝，还没有任何调用；返回值一取才真正发出。
     *
     * @param frozen 流水里冻结的内容：{@code body}（发起人填的参数）、{@code operator}、{@code reason}；发送时还有
     *               {@code requestId}、{@code issuedAtMs} 与 {@code approval}
     */
    private Supplier<ObjectNode> prepare(GmOpsCatalog.Command command, ObjectNode frozen, boolean preview) {
        ObjectNode body = frozen.path("body").deepCopy();
        return switch (command.target()) {
            case "mall" -> mall(command.name(), body, frozen);
            case "trade" -> trade(body, frozen, preview);
            case "account" -> account(command.name(), body, frozen);
            case "data" -> data(command.name(), body, frozen, preview);
            case "inbox" -> inbox(command.name(), body, frozen, preview);
            case "rank" -> removeRankEntry(body, frozen);
            case "match" -> resolveStrandedFormation(body, frozen, preview);
            default -> throw new GmGamePort.CallFailure("NOT_IMPLEMENTED", "下游还没有这条命令的接口", false, 0);
        };
    }

    private Supplier<ObjectNode> mall(String name, ObjectNode body, ObjectNode frozen) {
        if (name.startsWith("manual/")) {
            body.put("reason", field(frozen, "reason"));
        }
        body.put("requestId", field(frozen, "requestId"));
        copyApproval(frozen, body);
        return () -> mallCall(name, body, true);
    }

    private Supplier<ObjectNode> account(String name, ObjectNode body, ObjectNode frozen) {
        if (name.equals("ScheduleAccountDeletion")) {
            ScheduleAccountDeletionRequest.Builder request = merge(body, ScheduleAccountDeletionRequest.newBuilder())
                    .setOperator(field(frozen, "operator")).setReason(field(frozen, "reason"));
            required("playerId", request.getPlayerId());
            GmCommandJournal.approvalOf(frozen).ifPresent(request::setApproval);
            return () -> {
                AccountDeletionResponse reply = DubboGmGamePort.awaitRpc(login.scheduleAccountDeletion(request.build()), callBudgetMs, true);
                // 写库出错登录服也回「繁忙」：写没写进去它自己也不知道
                return accepted(toJson(reply), reply.getErrorMessage().getId(), LoginErrorTip.login_error.kLoginAccountDeletionBusy_VALUE, true);
            };
        }
        ResetAccountRealNameRequest.Builder request = merge(body, ResetAccountRealNameRequest.newBuilder())
                .setOperator(field(frozen, "operator")).setReason(field(frozen, "reason"));
        if ((request.getPlayerId() != 0) == !request.getAccount().isEmpty()) {
            throw invalid("playerId 与 account 恰好填一个");
        }
        GmCommandJournal.approvalOf(frozen).ifPresent(request::setApproval);
        return () -> {
            ResetAccountRealNameResponse reply = DubboGmGamePort.awaitRpc(login.resetAccountRealName(request.build()), callBudgetMs, true);
            return accepted(toJson(reply), reply.getErrorMessage().getId(), 0, true);
        };
    }

    private Supplier<ObjectNode> data(String name, ObjectNode body, ObjectNode frozen, boolean preview) {
        String path;
        switch (name) {
            case "recalls", "rollbacks" -> {
                if (name.equals("recalls") && !preview && !body.hasNonNull("planDigest")) {
                    throw invalid("先预览，再带上预览给出的 planDigest");
                }
                path = "/admin/" + name;
                body.put("reason", field(frozen, "reason")).put("dryRun", preview);
            }
            case "ops-jobs/cancel" -> path = "/admin/ops-jobs/" + takeId(body, "jobId") + "/cancel";
            default -> {
                path = "/admin/players/" + takeId(body, "player") + "/detach-orphan";
                body.put("reason", field(frozen, "reason"));
            }
        }
        copyApproval(frozen, body);
        HttpRequest.Builder request = http.gatewayRequest(path, field(frozen, "operator")).POST(json(body));
        idempotencyKey(request, frozen);
        return () -> object(exchange(request.build(), !preview), !preview);
    }

    private Supplier<ObjectNode> inbox(String name, ObjectNode body, ObjectNode frozen, boolean preview) {
        String path;
        switch (name) {
            case "GmSanctionPlayer" -> {
                GmSanctionPlayerRequest.Builder request = merge(body, GmSanctionPlayerRequest.newBuilder());
                if (request.getActionCase() == GmSanctionPlayerRequest.ActionCase.ACTION_NOT_SET) {
                    throw invalid("处罚内容恰好填一种");
                }
                path = required("playerId", request.getPlayerId()) + "/sanctions";
                body.put("reason", field(frozen, "reason")).put("issuedAtMs", field(frozen, "issuedAtMs"));
            }
            case "VoidItem" -> {
                VoidPlayerInboxItemRequest.Builder request = merge(body, VoidPlayerInboxItemRequest.newBuilder());
                path = required("playerId", request.getPlayerId()) + "/domains/" + request.getDomainValue()
                        + "/items/" + required("seq", request.getSeq()) + "/void";
                // reason 是发起人选的作废原因，申请的原因写进 note
                body.put("note", field(frozen, "reason"));
            }
            default -> {
                RevokeCosmeticGiftsRequest.Builder request = merge(body, RevokeCosmeticGiftsRequest.newBuilder());
                if (!preview && request.getExpectedPlanDigest().isEmpty()) {
                    throw invalid("先预览，再把预览给出的 plan_digest 填进 expectedPlanDigest");
                }
                path = required("senderPlayerId", request.getSenderPlayerId()) + "/cosmetic-gifts/revoke";
                body.put("reason", field(frozen, "reason")).put("dryRun", preview);
            }
        }
        copyApproval(frozen, body);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(inboxUrl + "/admin/inbox/players/" + path))
                .header("Content-Type", "application/json")
                .header("X-Game-Admin-Token", secrets.inbox())
                .header("X-Game-Operator", field(frozen, "operator"))
                .POST(json(body));
        idempotencyKey(request, frozen);
        return () -> {
            ObjectNode reply = object(exchange(request.build(), !preview), !preview);
            return accepted(reply, reply.path("error_message").path("id").asInt(),
                    PlayerInboxErrorTip.player_inbox_error.kPlayerInboxStoreUnavailable_VALUE, !preview);
        };
    }

    private Supplier<ObjectNode> removeRankEntry(ObjectNode body, ObjectNode frozen) {
        RemoveRankEntryRequest.Builder request = merge(body, RemoveRankEntryRequest.newBuilder())
                .setRequestId(frozen.path("requestId").asLong());
        required("boardId", request.getBoardId());
        required("entityId", request.getEntityId());
        GmCommandJournal.approvalOf(frozen).ifPresent(request::setApproval);
        return () -> {
            RankAdminResponse reply = DubboGmGamePort.awaitRpc(rank.removeRankEntry(ServiceCallSignatures.sign(
                    RankAdminService.REMOVE_METHOD, request.build(), "admin", secrets.rank(), System.currentTimeMillis())), callBudgetMs, true);
            return accepted(toJson(reply), reply.getErrorMessage().getId(), CommonErrorTip.common_error.kServiceUnavailable_VALUE, true);
        };
    }

    private Supplier<ObjectNode> trade(ObjectNode body, ObjectNode frozen, boolean preview) {
        ResolveManualContractRequest.Builder request = merge(body, ResolveManualContractRequest.newBuilder())
                .setMode(preview ? ManualContractMode.MANUAL_CONTRACT_MODE_DRY_RUN : ManualContractMode.MANUAL_CONTRACT_MODE_EXECUTE)
                .setOperator(field(frozen, "operator"))
                .setReason(field(frozen, "reason"));
        required("commerceId", request.getCommerceId());
        GmCommandJournal.approvalOf(frozen).ifPresent(request::setApproval);
        return () -> {
            ResolveManualContractResponse reply = resolveManualContract(request.build(), !preview);
            if (!preview) {
                requireExecuted(reply);
            }
            return toJson(reply);
        };
    }

    private static void requireExecuted(ResolveManualContractResponse reply) {
        switch (reply.getVerdict()) {
            case MANUAL_CONTRACT_VERDICT_OK -> {
            }
            case MANUAL_CONTRACT_VERDICT_NOT_FOUND, MANUAL_CONTRACT_VERDICT_REFUSED, MANUAL_CONTRACT_VERDICT_VERSION_CHANGED ->
                    throw new GmGamePort.CallFailure(reply.getVerdict().name(), reply.getRefusal(), false, 0);
            // 读库失败或没提交成：同一个批准号重发，交易那边会认出来
            case MANUAL_CONTRACT_VERDICT_RETRY -> throw new GmGamePort.CallFailure("TRADE_RETRY", reply.getRefusal(), true, 0);
            default -> throw new GmGamePort.CallFailure("INVALID_RESPONSE", "交易服务的答复无法识别", true, 0);
        }
    }

    private Supplier<ObjectNode> resolveStrandedFormation(ObjectNode body, ObjectNode frozen, boolean preview) {
        ResolveStrandedFormationRequest.Builder request = merge(body, ResolveStrandedFormationRequest.newBuilder())
                .setMode(preview ? StrandedFormationMode.STRANDED_FORMATION_MODE_DRY_RUN : StrandedFormationMode.STRANDED_FORMATION_MODE_ABORT)
                .setOperatorName(field(frozen, "operator"))
                .setReason(field(frozen, "reason"));
        required("battleId", request.getBattleId());
        if (request.getExpectDigest().isEmpty()) {
            throw invalid("先查这一局，再把查到的 digest 填进 expectDigest");
        }
        GmCommandJournal.approvalOf(frozen).ifPresent(request::setApproval);
        return () -> {
            ResolveStrandedFormationResponse reply = strandedCall(request.build(), !preview);
            if (!preview) {
                requireAborted(reply);
            }
            return toJson(reply);
        };
    }

    private static void requireAborted(ResolveStrandedFormationResponse reply) {
        switch (reply.getVerdict()) {
            case STRANDED_FORMATION_VERDICT_ELIGIBLE -> {
            }
            // 每一种都没有写库，要求稍后再来的也一样：要做就重新发起
            case STRANDED_FORMATION_VERDICT_REFUSED, STRANDED_FORMATION_VERDICT_CHANGED, STRANDED_FORMATION_VERDICT_RESOLVED,
                 STRANDED_FORMATION_VERDICT_NOT_FOUND, STRANDED_FORMATION_VERDICT_RETRY ->
                    throw new GmGamePort.CallFailure(reply.getVerdict().name(), reply.getRefusal(), false, 0);
            default -> throw new GmGamePort.CallFailure("INVALID_RESPONSE", "匹配服务的答复无法识别", true, 0);
        }
    }

    // ------------------------------------------------------------------ 只读

    /** 过了截止还没有终局的成局，按局号翻页。 */
    ObjectNode strandedFormations(long afterBattleId, int limit) {
        ListStrandedFormationsResponse reply = DubboGmGamePort.awaitRpc(match.listStrandedFormations(ServiceCallSignatures.sign(
                MatchInternalService.LIST_STRANDED_METHOD,
                ListStrandedFormationsRequest.newBuilder().setAfterBattleId(afterBattleId).setLimit(limit).build(),
                MatchInternalService.STRANDED_CALLER, secrets.formation(), System.currentTimeMillis())), callBudgetMs, false);
        if (reply.getRetry()) {
            throw new GmGamePort.CallFailure("UNAVAILABLE", "匹配服务这一次没读成，稍后再试", false, 0);
        }
        return toJson(reply);
    }

    /** 一局的现状：归哪一类、差在哪、能不能作废、全员的票，以及起草要填的 digest。 */
    ObjectNode strandedFormation(String operator, long battleId) {
        return toJson(strandedCall(ResolveStrandedFormationRequest.newBuilder().setBattleId(battleId)
                .setMode(StrandedFormationMode.STRANDED_FORMATION_MODE_SHOW).setOperatorName(operator).build(), false));
    }

    /** 商城的只读管理接口（人工待办、订单、SKU 列表）。 */
    ObjectNode mallRead(String name, ObjectNode query) {
        return mallCall(name, query, false);
    }

    ObjectNode manualContracts(String operator, long afterUpdatedMs, long afterCommerceId, int limit) {
        ListManualContractsRequest request = ListManualContractsRequest.newBuilder()
                .setAfterUpdatedMs(afterUpdatedMs).setAfterCommerceId(afterCommerceId).setLimit(limit).build();
        byte[] reply = tradeCall("/admin/trade/manual/list", operator, request.toBuilder()
                .setAuth(tradeAuth("trade.TradeAdmin/ListManualContracts", request)).build(), false);
        ListManualContractsResponse.Builder page = parse(ListManualContractsResponse.parser(), reply, false).toBuilder();
        // 过程原文是给工具解的字节，后台用不上
        page.getContractsBuilderList().forEach(TradeCommerceRecord.Builder::clearWorkflowProto);
        return toJson(page.build());
    }

    /** 一份转人工合同的现状：合同、资产腿、两方归属，以及每个动作现在能不能做。 */
    ObjectNode manualContract(String operator, long commerceId) {
        ResolveManualContractResponse.Builder reply = resolveManualContract(ResolveManualContractRequest.newBuilder()
                .setCommerceId(commerceId).setMode(ManualContractMode.MANUAL_CONTRACT_MODE_SHOW).setOperator(operator).build(), false).toBuilder();
        if (reply.hasRecord()) {
            reply.getRecordBuilder().clearWorkflowProto();
        }
        if (reply.hasLinked()) {
            reply.getLinkedBuilder().clearWorkflowProto();
        }
        return toJson(reply.build());
    }

    /** 回收 / 回档作业的现状。 */
    ObjectNode opsJob(String operator, String jobId) {
        return object(exchange(http.gatewayRequest("/admin/ops-jobs/" + jobId, operator).GET().build(), false), false);
    }

    // ------------------------------------------------------------------ 各通道的签名与调用

    /** 商城管理口：对时刻、随机数、路径与正文摘要签名。 */
    private ObjectNode mallCall(String name, ObjectNode body, boolean writing) {
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        URI uri = URI.create(mallUrl + "/internal/admin/" + name);
        String timestamp = Long.toString(System.currentTimeMillis());
        String nonce = UUID.randomUUID().toString();
        String canonical = String.join("\n", "v1", "admin", mallSubject, timestamp, nonce, "POST", uri.getRawPath(), sha256Hex(bytes));
        return object(exchange(HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .header("X-Commerce-Subject", mallSubject)
                .header("X-Commerce-Timestamp", timestamp)
                .header("X-Commerce-Nonce", nonce)
                .header("X-Commerce-Signature", hmacHex(secrets.mall(), canonical))
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), writing), writing);
    }

    private ResolveStrandedFormationResponse strandedCall(ResolveStrandedFormationRequest request, boolean writing) {
        return DubboGmGamePort.awaitRpc(match.resolveStrandedFormation(ServiceCallSignatures.sign(MatchInternalService.RESOLVE_STRANDED_METHOD,
                request, MatchInternalService.STRANDED_CALLER, secrets.formation(), System.currentTimeMillis())), callBudgetMs, writing);
    }

    private ResolveManualContractResponse resolveManualContract(ResolveManualContractRequest request, boolean writing) {
        byte[] reply = tradeCall("/admin/trade/manual/resolve", request.getOperator(), request.toBuilder()
                .setAuth(tradeAuth("trade.TradeAdmin/ResolveManualContract", request)).build(), writing);
        return parse(ResolveManualContractResponse.parser(), reply, writing);
    }

    private byte[] tradeCall(String path, String operator, Message signed, boolean writing) {
        return exchange(HttpRequest.newBuilder(URI.create(tradeUrl + path))
                .header("Content-Type", "application/x-protobuf")
                .header("X-Game-Admin-Token", adminToken)
                .header("X-Game-Operator", operator)
                .POST(HttpRequest.BodyPublishers.ofByteArray(signed.toByteArray())).build(), writing);
    }

    /** 交易人工处置的专用凭据。规范串同 {@link ServiceCallSignatures}，只是方法名沿用 gRPC 全名、不带开头的斜杠。 */
    private ServiceCallAuth tradeAuth(String method, Message request) {
        long now = System.currentTimeMillis();
        String canonical = String.join("\n", "v1", method, TRADE_CALLER, Long.toString(now), ServiceCallSignatures.digest(request));
        return ServiceCallAuth.newBuilder().setCaller(TRADE_CALLER).setTimestampMs(now)
                .setSignatureHex(hmacHex(secrets.trade(), canonical)).build();
    }

    /** 发一次 HTTP；回 2xx 的正文，其余一律 {@link GmGamePort.CallFailure}。 */
    private byte[] exchange(HttpRequest request, boolean writing) {
        GmHttp.Reply reply;
        try {
            reply = http.send(request, HTTP_TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GmGamePort.CallFailure("CANCELLED", "调用被中断", writing, 0);
        } catch (IOException e) {
            log.warn("ops call did not complete method={} uri={} writing={}", request.method(), request.uri(), writing, e);
            throw new GmGamePort.CallFailure("UNAVAILABLE", writing ? "没有拿到下游的答复，结果未知" : "下游服务调用失败", writing, 0);
        }
        if (reply.status() / 100 == 2) {
            return reply.body();
        }
        throw new GmGamePort.CallFailure("HTTP_" + reply.status(), shortened(new String(reply.body(), StandardCharsets.UTF_8)),
                writing && !REFUSED_STATUSES.contains(reply.status()), 0);
    }

    // ------------------------------------------------------------------ 小件

    /** 回包里带提示码就是没执行；只有「下游的存储不可用」判不了写没写进去，写命令按结果未知收。 */
    private static ObjectNode accepted(ObjectNode reply, int tip, int storageUnavailableTip, boolean writing) {
        if (tip != 0) {
            throw new GmGamePort.CallFailure("SERVER_TIP", shortened(reply.toString()), writing && tip == storageUnavailableTip, tip);
        }
        return reply;
    }

    private static <B extends Message.Builder> B merge(ObjectNode body, B builder) {
        try {
            JsonFormat.parser().merge(body.toString(), builder);
            return builder;
        } catch (InvalidProtocolBufferException e) {
            throw invalid("命令参数格式无效：" + e.getMessage());
        }
    }

    private static <T> T parse(Parser<T> parser, byte[] reply, boolean writing) {
        try {
            return parser.parseFrom(reply);
        } catch (InvalidProtocolBufferException e) {
            throw unreadable(writing);
        }
    }

    private ObjectNode object(byte[] reply, boolean writing) {
        try {
            if (json.readTree(reply) instanceof ObjectNode object) {
                return object;
            }
        } catch (IOException e) {
            log.warn("ops reply is not valid JSON writing={}", writing, e);
        }
        throw unreadable(writing);
    }

    private ObjectNode toJson(Message message) {
        try {
            return (ObjectNode) json.readTree(PRINTER.print(message));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot render the downstream reply as JSON", e);
        }
    }

    private static HttpRequest.BodyPublisher json(ObjectNode body) {
        return HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8);
    }

    private static String field(ObjectNode frozen, String name) {
        return frozen.path(name).asText();
    }

    private static void copyApproval(ObjectNode frozen, ObjectNode body) {
        JsonNode approval = frozen.get("approval");
        if (approval != null) {
            body.set("approval", approval);
        }
    }

    private static void idempotencyKey(HttpRequest.Builder request, ObjectNode frozen) {
        String requestId = field(frozen, "requestId");
        if (!requestId.isEmpty()) {
            request.header("Idempotency-Key", requestId);
        }
    }

    private static String required(String name, long value) {
        if (value == 0) {
            throw invalid(name + " 必填");
        }
        return Long.toUnsignedString(value);
    }

    /** 取出放进路径里的号码。 */
    private static String takeId(ObjectNode body, String name) {
        JsonNode value = body.remove(name);
        if (value == null || !value.isTextual() || !value.textValue().matches("[1-9][0-9]{0,19}")) {
            throw invalid(name + " 必须是正整数文本");
        }
        return value.textValue();
    }

    private static String shortened(String text) {
        return text.length() <= MAX_MESSAGE_CHARS ? text : text.substring(0, MAX_MESSAGE_CHARS);
    }

    private static GmGamePort.CallFailure invalid(String message) {
        return new GmGamePort.CallFailure("INVALID_ARGUMENT", message, false, 0);
    }

    private static GmGamePort.CallFailure unreadable(boolean writing) {
        return new GmGamePort.CallFailure("INVALID_RESPONSE", "下游的答复读不懂", writing, 0);
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static String hmacHex(String secret, String canonical) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }
}
