package com.game.gm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.game.api.LoginAdminService;
import com.game.api.MatchInternalService;
import com.game.api.RankAdminService;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.gm.LoopbackServer.Answer;
import com.game.proto.TipInfoMessage;
import com.game.proto.common.base.ServiceCallAuth;
import com.game.proto.login.AccountDeletionBlocker;
import com.game.proto.login.AccountDeletionResponse;
import com.game.proto.login.ResetAccountRealNameRequest;
import com.game.proto.login.ResetAccountRealNameResponse;
import com.game.proto.match.ListStrandedFormationsResponse;
import com.game.proto.match.ResolveStrandedFormationRequest;
import com.game.proto.match.ResolveStrandedFormationResponse;
import com.game.proto.match.StrandedFormation;
import com.game.proto.match.StrandedFormationMode;
import com.game.proto.match.StrandedFormationVerdict;
import com.game.proto.rank.RankAdminResponse;
import com.game.proto.rank.RemoveRankEntryRequest;
import com.game.proto.trade.ListManualContractsResponse;
import com.game.proto.trade.ManualContractMode;
import com.game.proto.trade.ManualContractVerdict;
import com.game.proto.trade.ResolveManualContractRequest;
import com.game.proto.trade.ResolveManualContractResponse;
import com.game.proto.trade.TradeCommerceRecord;
import com.game.table.LoginErrorTip;
import com.game.table.PlayerInboxErrorTip;
import com.google.protobuf.ByteString;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** 运维命令从起草、批准到执行走一遍真的流水与真的 HTTP：白名单、双人复核、预览、结果未知，以及发给每个下游的请求。 */
class GmOpsControllerTest {

    private static final String MALL_SECRET = "m".repeat(32);
    private static final String TRADE_SECRET = "t".repeat(32);
    private static final String RANK_SECRET = "r".repeat(32);
    private static final String FORMATION_SECRET = "f".repeat(32);
    private static final String REASON = "工单 9";
    private static final String CONTRACT = "{'commerceId':'9','action':'refund','expectVersion':'3','expectTarget':'staging'}";
    private static final String STRANDED = "{'battleId':'77','expectDigest':'aa','expectTarget':'prod'}";

    private final ObjectMapper json = JsonMapper.builder().enable(JsonReadFeature.ALLOW_SINGLE_QUOTES).build();
    private final LoginAdminService login = mock(LoginAdminService.class);
    private final RankAdminService rank = mock(RankAdminService.class);
    private final MatchInternalService match = mock(MatchInternalService.class);
    private LoopbackServer server;
    private GmAdminProperties properties;
    private GmHttp http;
    private JdbcTemplate jdbc;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        server = new LoopbackServer();
        properties = new GmAdminProperties(server.url(), "data-token", false, false, false, 5000L, Map.of(
                "alice-token", operator("alice", "gm_operator"),
                "bob-token", operator("bob", "gm_approver"),
                "carol-token", operator("carol", "gm_auditor"),
                "mailer-token", new GmAdminProperties.OperatorEntry("mailer", List.of("gm:mail:approve")),
                "root-token", new GmAdminProperties.OperatorEntry("root", List.of("*"))),
                false, new GmAdminProperties.Ops(server.url() + "/commerce/", "", server.url(), server.url()), null);
        http = new GmHttp(properties);
        DataSource source = GmTestDatabase.open();
        jdbc = new JdbcTemplate(source);
        GmCommandJournal journal = new GmCommandJournal(jdbc, json, new DataSourceTransactionManager(source)).withDualControlRequired(true);
        GmAdminAuth auth = new GmAdminAuth(properties.operators(), null, true);
        GmOpsDownstream downstream = new GmOpsDownstream(json, http, properties,
                new GmOpsDownstream.Secrets(MALL_SECRET, "inbox-token", TRADE_SECRET, RANK_SECRET, FORMATION_SECRET), login, rank, match);
        mvc = MockMvcBuilders.standaloneSetup(new GmOpsController(json, auth, downstream, journal),
                new GmController(json, auth, mock(GmGamePort.class), journal, http)).build();
    }

    @AfterEach
    void tearDown() {
        http.close();
        server.close();
    }

    @Test
    void 目录外的命令和字段_合不上下游定义的参数_起草时就拒绝_不建申请也不出网() throws Exception {
        refusedDraft("inbox", "Purge", "{}");
        refusedDraft("rank", "DeleteRankGeneration", "{'boardId':'1'}");
        for (String field : List.of("operator", "reason", "requestId", "issuedAtMs", "approval", "dryRun")) {
            assertThat(refusedDraft("inbox", "GmSanctionPlayer", "{'playerId':'42','blockGain':{},'" + field + "':'x'}")).contains(field);
        }
        refusedDraft("inbox", "GmSanctionPlayer", "{'playerId':'42'}");
        refusedDraft("inbox", "RevokeCosmeticGifts", "{'senderPlayerId':'42'}");
        refusedDraft("account", "ResetAccountRealName", "{'playerId':'42','account':'a'}");
        refusedDraft("data", "recalls", "{'players':['42']}");
        refusedDraft("data", "players/detach-orphan", "{'player':'../zones'}");
        refusedDraft("rank", "RemoveRankEntry", "{'boardId':'x','entityId':'42'}");
        post("alice", "/gm/ops/drafts", draft("mall", "skus/stock", "{'skuId':5}").put("reason", "第一行\n第二行"), 400);
        assertThat(journaled()).isZero();
        assertThat(server.calls).isEmpty();
    }

    @Test
    void 同一人不能批自己的申请_复核权限按下游分开_批准后仍由发起人执行() throws Exception {
        String id = post("root", "/gm/ops/drafts",
                draft("rank", "RemoveRankEntry", "{'boardId':'7','generation':'2','entityId':'42'}"), 200).path("id").asText();
        String approve = "/gm/commands/" + id + "/approve";
        String send = "/gm/ops/commands/" + id + "/send";
        assertThat(post("root", approve, "", 403).path("message").asText()).contains("禁止自批");
        post("alice", approve, "", 403);
        post("mailer", approve, "", 403);
        post("root", send, "", 412);
        verifyNoInteractions(rank);

        when(rank.removeRankEntry(any())).thenReturn(CompletableFuture.completedFuture(RankAdminResponse.getDefaultInstance()));
        post("bob", approve, "", 200);
        post("alice", send, "", 403);
        assertThat(post("root", send, "", 200).path("status").asText()).isEqualTo("EXECUTED");
        // 已经执行过的再点一次，只回原来的结果
        post("root", send, "", 200);

        ArgumentCaptor<RemoveRankEntryRequest> sent = ArgumentCaptor.forClass(RemoveRankEntryRequest.class);
        verify(rank, times(1)).removeRankEntry(sent.capture());
        RemoveRankEntryRequest request = sent.getValue();
        new ServiceCallSignatures(Map.of("admin", RANK_SECRET), System::currentTimeMillis).verify(RankAdminService.REMOVE_METHOD, request);
        assertThat(Long.toString(request.getRequestId())).isEqualTo(id);
        assertThat(request.getApproval().getApprovalId()).isEqualTo(id);
        assertThat(request.getApproval().getProposer()).isEqualTo("root");
        assertThat(request.getApproval().getApprover()).isEqualTo("bob");
    }

    @Test
    void 不能重试的命令结果未知后不给重试() throws Exception {
        String id = approved("inbox", "VoidItem",
                "{'playerId':'42','domain':'PLAYER_INBOX_DOMAIN_SCENE_GM_SANCTION','seq':'3','reason':'PLAYER_INBOX_VOID_CANCELLED'}");
        server.answers = call -> Answer.json(500, "boom");
        assertThat(send(id, 200)).isEqualTo("UNKNOWN");
        send(id, 409);
        assertThat(server.calls).hasSize(1);
        assertThat(server.lastCall().uri()).isEqualTo("/admin/inbox/players/42/domains/1/items/3/void");
        assertThat(json.readTree(server.lastCall().body()).path("note").asText()).isEqualTo(REASON);
    }

    @Test
    void 能重试的命令沿用同一个批准号直到有定论_重试被拒绝不会改记成没执行过() throws Exception {
        String id = approved("data", "ops-jobs/cancel", "{'jobId':'77'}");
        server.answers = call -> Answer.json(503, "{}");
        assertThat(send(id, 200)).isEqualTo("UNKNOWN");
        server.answers = call -> Answer.json(409, "{}");
        assertThat(send(id, 200)).isEqualTo("UNKNOWN");
        server.answers = call -> Answer.json(202, "{\"jobId\":\"77\"}");
        assertThat(send(id, 200)).isEqualTo("EXECUTED");
        assertThat(server.calls).hasSize(3).allSatisfy(call -> {
            assertThat(call.uri()).isEqualTo("/admin/ops-jobs/77/cancel");
            assertThat(call.header("Idempotency-Key")).isEqualTo(id);
            assertThat(json.readTree(call.body())).hasSize(1);
            assertApproval(json.readTree(call.body()), id);
        });
    }

    @Test
    void 第一次就被明确拒绝的命令到此为止() throws Exception {
        String id = approved("data", "players/detach-orphan", "{'player':'42'}");
        server.answers = call -> Answer.json(422, "{\"code\":\"not_an_orphan\"}");
        assertThat(send(id, 200)).isEqualTo("REJECTED");
        send(id, 409);
        assertThat(server.calls).hasSize(1);
        assertThat(server.lastCall().uri()).isEqualTo("/admin/players/42/detach-orphan");
        JsonNode body = json.readTree(server.lastCall().body());
        assertThat(body.has("player")).isFalse();
        assertThat(body.path("reason").asText()).isEqualTo(REASON);
        assertApproval(body, id);
    }

    @Test
    void 预览只读_不进流水也不带批准记录_没有预览的命令拒绝() throws Exception {
        String filter = "'players':['42'],'kind':'currency','currencyType':1,'sinceMs':1,'untilMs':2";
        server.answers = call -> Answer.json(200, "{\"dryRun\":true,\"planDigest\":\"aa\"}");
        assertThat(post("carol", "/gm/ops/preview", rehearsal("data", "recalls", "{" + filter + "}"), 200).path("planDigest").asText()).isEqualTo("aa");
        assertThat(server.lastCall().uri()).isEqualTo("/admin/recalls");
        assertThat(server.lastCall().header("X-Game-Operator")).isEqualTo("carol");
        assertThat(server.lastCall().header("Idempotency-Key")).isNull();
        assertThat(json.readTree(server.lastCall().body()).path("dryRun").asBoolean()).isTrue();
        assertThat(json.readTree(server.lastCall().body()).has("approval")).isFalse();
        post("carol", "/gm/ops/preview", rehearsal("rank", "RemoveRankEntry", "{'boardId':'7','entityId':'42'}"), 400);
        assertThat(journaled()).isZero();

        // 批准之前按冻结的参数再演练一次，申请本身不动
        String id = post("alice", "/gm/ops/drafts", draft("data", "recalls", "{" + filter + ",'planDigest':'aa'}"), 200).path("id").asText();
        post("bob", "/gm/ops/commands/" + id + "/preview", "", 200);
        assertThat(json.readTree(server.lastCall().body()).path("dryRun").asBoolean()).isTrue();
        assertThat(get("carol", "/gm/ops/commands/" + id, 200).path("status").asText()).isEqualTo("DRAFT");
        assertThat(get("carol", "/gm/ops/commands/" + id + "/audit", 200).path("records")).hasSize(1);
    }

    @Test
    void 商城命令按完整路径签名_请求号就是批准号_每次换随机数() throws Exception {
        String id = approved("mall", "manual/orders/resolve", "{'orderId':'O1','action':'RETRY_DELIVERY'}");
        assertThat(send(id, 200)).isEqualTo("EXECUTED");
        LoopbackServer.Call call = server.lastCall();
        assertThat(call.uri()).isEqualTo("/commerce/internal/admin/manual/orders/resolve");
        assertThat(call.header("X-Commerce-Subject")).isEqualTo("mall-admin");
        assertThat(call.header("X-Commerce-Signature")).isEqualTo(hmac(MALL_SECRET, String.join("\n", "v1", "admin", "mall-admin",
                call.header("X-Commerce-Timestamp"), call.header("X-Commerce-Nonce"), "POST", call.uri(), sha256(call.body()))));
        JsonNode body = json.readTree(call.body());
        assertThat(body.path("requestId").asText()).isEqualTo(id);
        assertThat(body.path("reason").asText()).isEqualTo(REASON);
        assertApproval(body, id);

        // SKU 的写接口没有原因这一项
        send(approved("mall", "skus/stock", "{'skuId':5,'expectedRevision':3,'delta':-2}"), 200);
        assertThat(json.readTree(server.lastCall().body()).has("reason")).isFalse();
        get("carol", "/gm/ops/mall/orders/O1", 200);
        assertThat(server.lastCall().uri()).isEqualTo("/commerce/internal/admin/order-view");
        assertThat(server.calls.stream().map(each -> each.header("X-Commerce-Nonce")).toList()).hasSize(3).doesNotHaveDuplicates();
    }

    @Test
    void 下游的答复读不懂时_查询算失败_写命令算结果未知() throws Exception {
        server.answers = call -> Answer.json(200, "[]");
        get("carol", "/gm/ops/mall/skus", 502);
        assertThat(send(approved("mall", "skus/stock", "{'skuId':5,'expectedRevision':3,'delta':-2}"), 200)).isEqualTo("UNKNOWN");
    }

    @Test
    void 撤回赠礼与处罚的请求由服务端填齐_只有存储不可用才算结果未知() throws Exception {
        String revoke = approved("inbox", "RevokeCosmeticGifts", "{'senderPlayerId':'42','issuedSinceMs':'100','expectedPlanDigest':'aa'}");
        server.answers = call -> Answer.json(200, "{\"newly_requested\":1}");
        assertThat(send(revoke, 200)).isEqualTo("EXECUTED");
        LoopbackServer.Call call = server.lastCall();
        assertThat(call.uri()).isEqualTo("/admin/inbox/players/42/cosmetic-gifts/revoke");
        assertThat(call.header("X-Game-Admin-Token")).isEqualTo("inbox-token");
        assertThat(call.header("X-Game-Operator")).isEqualTo("alice");
        assertThat(call.header("Idempotency-Key")).isEqualTo(revoke);
        JsonNode body = json.readTree(call.body());
        assertThat(body.get("dryRun").booleanValue()).isFalse();
        assertThat(body.path("expectedPlanDigest").asText()).isEqualTo("aa");
        assertThat(body.path("reason").asText()).isEqualTo(REASON);
        assertApproval(body, revoke);

        String sanction = approved("inbox", "GmSanctionPlayer", "{'playerId':'42','blockGain':{}}");
        server.answers = tip(PlayerInboxErrorTip.player_inbox_error.kPlayerInboxStoreUnavailable_VALUE);
        assertThat(send(sanction, 200)).isEqualTo("UNKNOWN");
        String issuedAtMs = json.readTree(server.lastCall().body()).path("issuedAtMs").asText();
        assertThat(issuedAtMs).matches("[1-9][0-9]+");
        send(sanction, 200);
        // 冻结时刻进内容摘要，重试不能变
        assertThat(json.readTree(server.lastCall().body()).path("issuedAtMs").asText()).isEqualTo(issuedAtMs);

        String refused = approved("inbox", "GmSanctionPlayer", "{'playerId':'42','unblockGain':{}}");
        server.answers = tip(PlayerInboxErrorTip.player_inbox_error.kPlayerInboxItemStateConflict_VALUE);
        assertThat(send(refused, 200)).isEqualTo("REJECTED");
    }

    @Test
    void 交易合同起草时先演练_判定不可执行就不建申请_要求重试的按结果未知() throws Exception {
        server.answers = verdict(ManualContractVerdict.MANUAL_CONTRACT_VERDICT_REFUSED, "leg pending");
        assertThat(post("alice", "/gm/ops/drafts", draft("trade", "ResolveManualContract", CONTRACT), 409).path("message").asText())
                .contains("leg pending");
        assertThat(journaled()).isZero();
        ResolveManualContractRequest rehearsal = ResolveManualContractRequest.parseFrom(server.lastCall().body());
        assertThat(rehearsal.getMode()).isEqualTo(ManualContractMode.MANUAL_CONTRACT_MODE_DRY_RUN);
        assertThat(rehearsal.hasApproval()).isFalse();

        server.answers = verdict(ManualContractVerdict.MANUAL_CONTRACT_VERDICT_OK, "");
        String id = approved("trade", "ResolveManualContract", CONTRACT);
        server.answers = verdict(ManualContractVerdict.MANUAL_CONTRACT_VERDICT_RETRY, "db busy");
        assertThat(send(id, 200)).isEqualTo("UNKNOWN");
        server.answers = verdict(ManualContractVerdict.MANUAL_CONTRACT_VERDICT_OK, "");
        assertThat(send(id, 200)).isEqualTo("EXECUTED");

        LoopbackServer.Call call = server.lastCall();
        assertThat(call.uri()).isEqualTo("/admin/trade/manual/resolve");
        assertThat(call.header("X-Game-Admin-Token")).isEqualTo("data-token");
        ResolveManualContractRequest executed = ResolveManualContractRequest.parseFrom(call.body());
        assertThat(executed.getMode()).isEqualTo(ManualContractMode.MANUAL_CONTRACT_MODE_EXECUTE);
        assertThat(executed.getExpectVersion()).isEqualTo(3L);
        assertThat(executed.getOperator()).isEqualTo("alice");
        assertThat(executed.getReason()).isEqualTo(REASON);
        assertThat(executed.getApproval().getApprovalId()).isEqualTo(id);
        ServiceCallAuth proof = executed.getAuth();
        assertThat(proof.getSignatureHex()).isEqualTo(hmac(TRADE_SECRET, String.join("\n", "v1", "trade.TradeAdmin/ResolveManualContract",
                "ops-commerce", Long.toString(proof.getTimestampMs()), sha256(executed.toBuilder().clearAuth().build().toByteArray()))));
    }

    @Test
    void 列出转人工的合同时不带过程原文() throws Exception {
        server.answers = call -> new Answer(200, ListManualContractsResponse.newBuilder().setTarget("staging")
                .addContracts(TradeCommerceRecord.newBuilder().setCommerceId(9L).setWorkflowProto(ByteString.copyFromUtf8("raw"))).build().toByteArray());
        JsonNode contract = get("carol", "/gm/ops/trade/contracts?limit=10", 200).path("contracts").path(0);
        assertThat(contract.path("commerceId").asText()).isEqualTo("9");
        assertThat(contract.path("workflowProto").asText()).isEmpty();
    }

    @Test
    void 滞留成局起草时先演练_带内结论都算没执行_没拿到答复才是结果未知且不能重试() throws Exception {
        assertThat(refusedDraft("match", "ResolveStrandedFormation", "{'battleId':'77','expectTarget':'prod'}")).contains("digest");
        stranded(StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_REFUSED, "auto_recoverable");
        assertThat(post("alice", "/gm/ops/drafts", draft("match", "ResolveStrandedFormation", STRANDED), 409).path("message").asText())
                .contains("auto_recoverable");
        assertThat(journaled()).isZero();
        assertThat(lastStranded().getMode()).isEqualTo(StrandedFormationMode.STRANDED_FORMATION_MODE_DRY_RUN);
        assertThat(lastStranded().hasApproval()).isFalse();

        for (StrandedFormationVerdict verdict : List.of(StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_CHANGED,
                StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_RESOLVED, StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_RETRY)) {
            stranded(StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_ELIGIBLE, "");
            String id = approved("match", "ResolveStrandedFormation", STRANDED);
            stranded(verdict, "");
            assertThat(send(id, 200)).as("%s", verdict).isEqualTo("REJECTED");
        }

        stranded(StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_ELIGIBLE, "");
        String id = approved("match", "ResolveStrandedFormation", STRANDED);
        assertThat(send(id, 200)).isEqualTo("EXECUTED");
        ResolveStrandedFormationRequest sent = lastStranded();
        new ServiceCallSignatures(Map.of("ops-formation", FORMATION_SECRET), System::currentTimeMillis)
                .verify("/match.MatchInternal/ResolveStrandedFormation", sent);
        assertThat(sent.getMode()).isEqualTo(StrandedFormationMode.STRANDED_FORMATION_MODE_ABORT);
        assertThat(sent.getBattleId()).isEqualTo(77L);
        assertThat(sent.getExpectDigest()).isEqualTo("aa");
        assertThat(sent.getExpectTarget()).isEqualTo("prod");
        assertThat(sent.getOperatorName()).isEqualTo("alice");
        assertThat(sent.getReason()).isEqualTo(REASON);
        assertThat(sent.getApproval().getApprovalId()).isEqualTo(id);
        assertThat(sent.getApproval().getApprover()).isEqualTo("bob");

        String lost = approved("match", "ResolveStrandedFormation", STRANDED);
        when(match.resolveStrandedFormation(any())).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("commit outcome unknown")));
        assertThat(send(lost, 200)).isEqualTo("UNKNOWN");
        send(lost, 409);
    }

    @Test
    void 滞留成局的列表与单局现状只要看的权限_没读成算失败() throws Exception {
        when(match.listStrandedFormations(any())).thenReturn(CompletableFuture.completedFuture(ListStrandedFormationsResponse.newBuilder()
                .addFormations(StrandedFormation.newBuilder().setBattleId(77L).setRefusal("deadline_not_due")).setNextBattleId(77L).build()));
        JsonNode page = get("carol", "/gm/ops/match/formations?limit=1", 200);
        assertThat(page.path("formations").path(0).path("battleId").asText()).isEqualTo("77");
        assertThat(page.path("nextBattleId").asText()).isEqualTo("77");
        when(match.listStrandedFormations(any())).thenReturn(CompletableFuture.completedFuture(
                ListStrandedFormationsResponse.newBuilder().setRetry(true).build()));
        get("carol", "/gm/ops/match/formations", 502);
        get("carol", "/gm/ops/match/formations?limit=101", 400);

        stranded(StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_ELIGIBLE, "");
        assertThat(get("carol", "/gm/ops/match/formations/77", 200).path("verdict").asText()).isEqualTo("STRANDED_FORMATION_VERDICT_ELIGIBLE");
        assertThat(lastStranded().getMode()).isEqualTo(StrandedFormationMode.STRANDED_FORMATION_MODE_SHOW);
        get("mailer", "/gm/ops/match/formations/77", 403);
        assertThat(journaled()).isZero();
    }

    private void stranded(StrandedFormationVerdict verdict, String refusal) {
        when(match.resolveStrandedFormation(any())).thenReturn(CompletableFuture.completedFuture(
                ResolveStrandedFormationResponse.newBuilder().setVerdict(verdict).setRefusal(refusal).build()));
    }

    private ResolveStrandedFormationRequest lastStranded() {
        ArgumentCaptor<ResolveStrandedFormationRequest> sent = ArgumentCaptor.forClass(ResolveStrandedFormationRequest.class);
        verify(match, atLeastOnce()).resolveStrandedFormation(sent.capture());
        return sent.getValue();
    }

    @Test
    void 账号命令走登录服_凭据被拒是明确拒绝_断线是结果未知() throws Exception {
        String reset = approved("account", "ResetAccountRealName", "{'account':'acc-1'}");
        when(login.resetAccountRealName(any())).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("connection lost")));
        assertThat(send(reset, 200)).isEqualTo("UNKNOWN");
        when(login.resetAccountRealName(any())).thenReturn(CompletableFuture.completedFuture(
                ResetAccountRealNameResponse.newBuilder().setHadRealName(true).build()));
        assertThat(send(reset, 200)).isEqualTo("EXECUTED");
        ArgumentCaptor<ResetAccountRealNameRequest> sent = ArgumentCaptor.forClass(ResetAccountRealNameRequest.class);
        verify(login, times(2)).resetAccountRealName(sent.capture());
        assertThat(sent.getValue().getAccount()).isEqualTo("acc-1");
        assertThat(sent.getValue().getOperator()).isEqualTo("alice");
        assertThat(sent.getValue().getReason()).isEqualTo(REASON);
        assertThat(sent.getValue().getApproval().getApprovalId()).isEqualTo(reset);

        String deletion = approved("account", "ScheduleAccountDeletion", "{'playerId':'42'}");
        when(login.scheduleAccountDeletion(any())).thenReturn(CompletableFuture.failedFuture(
                TriRpcStatus.fromCode(TriRpcStatus.Code.UNAUTHENTICATED).asException()));
        assertThat(send(deletion, 200)).isEqualTo("REJECTED");
    }

    @Test
    void 代办注销_登录服回繁忙是结果未知可以重试_被业务挡住是明确拒绝并列出原因() throws Exception {
        String busy = approved("account", "ScheduleAccountDeletion", "{'playerId':'42'}");
        when(login.scheduleAccountDeletion(any())).thenReturn(CompletableFuture.completedFuture(
                deletionTip(LoginErrorTip.login_error.kLoginAccountDeletionBusy_VALUE).build()));
        assertThat(send(busy, 200)).isEqualTo("UNKNOWN");
        when(login.scheduleAccountDeletion(any())).thenReturn(CompletableFuture.completedFuture(AccountDeletionResponse.getDefaultInstance()));
        assertThat(send(busy, 200)).isEqualTo("EXECUTED");

        String blocked = approved("account", "ScheduleAccountDeletion", "{'playerId':'43'}");
        when(login.scheduleAccountDeletion(any())).thenReturn(CompletableFuture.completedFuture(
                deletionTip(LoginErrorTip.login_error.kLoginAccountDeletionBlocked_VALUE)
                        .addBlockers(AccountDeletionBlocker.newBuilder().setPlayerId(43).setReason("guild_leader")).build()));
        assertThat(send(blocked, 200)).isEqualTo("REJECTED");
        assertThat(get("alice", "/gm/ops/commands/" + blocked, 200).toString()).contains("guild_leader");
    }

    private static AccountDeletionResponse.Builder deletionTip(int id) {
        return AccountDeletionResponse.newBuilder().setErrorMessage(TipInfoMessage.newBuilder().setId(id));
    }

    @Test
    void 目录只列看得到的下游_没配地址或密钥的通道是关的() throws Exception {
        JsonNode catalog = get("carol", "/gm/ops/catalog", 200);
        assertThat(catalog.path("dualControl").asBoolean()).isTrue();
        assertThat(catalog.path("targets")).hasSize(GmOpsCatalog.TARGETS.size());
        assertThat(get("mailer", "/gm/ops/catalog", 200).path("targets")).isEmpty();

        GmOpsDownstream.Secrets secrets = new GmOpsDownstream.Secrets(MALL_SECRET, "inbox-token", TRADE_SECRET, RANK_SECRET, FORMATION_SECRET);
        GmAdminProperties bare = new GmAdminProperties(server.url(), null, null, null, null, null, null, null, null, null);
        assertThat(GmOpsCatalog.TARGETS).noneMatch(new GmOpsDownstream(json, http, bare, secrets, null, null, null)::enabled);
        GmOpsDownstream weak = new GmOpsDownstream(json, http, properties,
                new GmOpsDownstream.Secrets("short", "", "short", "short", "short"), login, rank, match);
        assertThat(GmOpsCatalog.TARGETS).filteredOn(weak::enabled).containsExactly("account", "data");
    }

    // ------------------------------------------------------------------ 小件

    private static GmAdminProperties.OperatorEntry operator(String name, String role) {
        return new GmAdminProperties.OperatorEntry(name, List.copyOf(GmAdminAuth.ROLES.get(role)));
    }

    private ObjectNode draft(String target, String command, String body) throws Exception {
        ObjectNode input = json.createObjectNode().put("clientRequestId", UUID.randomUUID().toString())
                .put("target", target).put("command", command).put("reason", REASON);
        input.set("body", json.readTree(body));
        return input;
    }

    private ObjectNode rehearsal(String target, String command, String body) throws Exception {
        ObjectNode input = draft(target, command, body);
        input.remove("clientRequestId");
        return input;
    }

    private String refusedDraft(String target, String command, String body) throws Exception {
        return post("alice", "/gm/ops/drafts", draft(target, command, body), 400).path("message").asText();
    }

    /** alice 起草、bob 批准；回命令号。 */
    private String approved(String target, String command, String body) throws Exception {
        String id = post("alice", "/gm/ops/drafts", draft(target, command, body), 200).path("id").asText();
        post("bob", "/gm/commands/" + id + "/approve", "", 200);
        return id;
    }

    /** 发起人执行；回执行之后的状态。 */
    private String send(String id, int expectedStatus) throws Exception {
        return post("alice", "/gm/ops/commands/" + id + "/send", "", expectedStatus).path("status").asText();
    }

    private JsonNode post(String user, String path, Object body, int expectedStatus) throws Exception {
        return call(MockMvcRequestBuilders.post(path).contentType(MediaType.APPLICATION_JSON).content(body.toString()), user, expectedStatus);
    }

    private JsonNode get(String user, String path, int expectedStatus) throws Exception {
        return call(MockMvcRequestBuilders.get(path), user, expectedStatus);
    }

    private JsonNode call(MockHttpServletRequestBuilder request, String user, int expectedStatus) throws Exception {
        MockHttpServletResponse response = mvc.perform(request.header("X-Gm-Token", user + "-token")).andReturn().getResponse();
        JsonNode reply = json.readTree(response.getContentAsByteArray());
        assertThat(response.getStatus()).as("%s", reply).isEqualTo(expectedStatus);
        return expectedStatus == 200 ? reply.path("result") : reply;
    }

    private Integer journaled() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM gm_command", Integer.class);
    }

    private static void assertApproval(JsonNode body, String id) {
        JsonNode approval = body.path("approval");
        assertThat(approval.path("approvalId").asText()).isEqualTo(id);
        assertThat(approval.path("proposer").asText()).isEqualTo("alice");
        assertThat(approval.path("approver").asText()).isEqualTo("bob");
        assertThat(approval.path("approvedAtMs").asLong()).isPositive();
    }

    private static Function<LoopbackServer.Call, Answer> tip(int id) {
        return call -> Answer.json(200, "{\"error_message\":{\"id\":" + id + "}}");
    }

    private static Function<LoopbackServer.Call, Answer> verdict(ManualContractVerdict verdict, String refusal) {
        return call -> new Answer(200, ResolveManualContractResponse.newBuilder().setVerdict(verdict).setRefusal(refusal).build().toByteArray());
    }

    private static String hmac(String secret, String text) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
