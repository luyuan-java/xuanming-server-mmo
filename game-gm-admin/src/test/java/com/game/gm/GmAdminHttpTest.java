package com.game.gm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.game.gm.LoopbackServer.Answer;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class GmAdminHttpTest {

    private static final String ADMIN_TOKEN = "gm-super-token-0123456789abcdef";
    private static final String AUDIT_ONLY_TOKEN = "gm-audit-only-token-0123456789";
    private static final String BAD_NAME_TOKEN = "gm-bad-name-token-0123456789";

    private final ObjectMapper mapper = new ObjectMapper();
    private LoopbackServer gateway;
    private GmHttp http;
    private MockMvc mvc;
    private FakeGmGamePort port;

    @BeforeEach
    void setUp() throws Exception {
        gateway = new LoopbackServer();
        gateway.answers = call -> Answer.json(200, "[{\"zoneId\":1,\"name\":\"S1\"}]");
        DataSource source = GmTestDatabase.open();
        GmCommandJournal journal = new GmCommandJournal(new JdbcTemplate(source), mapper, new DataSourceTransactionManager(source));
        GmAdminProperties props = new GmAdminProperties(gateway.url(), "gw-secret-key", true, true, true, 5000L,
                Map.of(
                        ADMIN_TOKEN, new GmAdminProperties.OperatorEntry("ops.admin", List.copyOf(GmAdminAuth.ALL_PERMISSIONS)),
                        AUDIT_ONLY_TOKEN, new GmAdminProperties.OperatorEntry("ops.auditor", List.of("gm:audit:read")),
                        BAD_NAME_TOKEN, new GmAdminProperties.OperatorEntry("bad|name", List.of("gm:audit:read"))), false, null, null);
        http = new GmHttp(props);
        GmAdminAuth auth = new GmAdminAuth(props.operators(), null, true);
        port = new FakeGmGamePort(mapper);
        GmController controller = new GmController(mapper, auth, port, journal, http);
        GmPlayerCommandController playerController = new GmPlayerCommandController(mapper, auth, port, journal);
        mvc = MockMvcBuilders.standaloneSetup(controller, playerController).build();
    }

    @AfterEach
    void tearDown() {
        http.close();
        gateway.close();
    }

    @Test
    void SpringBoot可按构造器绑定GmAdminProperties() {
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withUserConfiguration(PropertiesBindingTestConfig.class)
                .withPropertyValues(
                        "game.gm.gateway-url=http://game-data:18106",
                        "game.gm.allow-insecure-internal-gateway=true",
                        "game.gm.ops.mall-url=http://game-mall:18120",
                        "game.gm.oidc.issuer= https://idp.example ")
                .run(ctx -> {
                    org.assertj.core.api.Assertions.assertThat(ctx).hasSingleBean(GmAdminProperties.class);
                    GmAdminProperties bound = ctx.getBean(GmAdminProperties.class);
                    org.assertj.core.api.Assertions.assertThat(bound.gatewayUrl()).isEqualTo("http://game-data:18106");
                    org.assertj.core.api.Assertions.assertThat(bound.allowInsecureInternalGateway()).isTrue();
                    org.assertj.core.api.Assertions.assertThat(bound.ops()).isEqualTo(
                            new GmAdminProperties.Ops("http://game-mall:18120", "mall-admin", "", ""));
                    org.assertj.core.api.Assertions.assertThat(bound.oidc().issuer()).isEqualTo("https://idp.example");
                });
    }

    @org.springframework.boot.context.properties.EnableConfigurationProperties(GmAdminProperties.class)
    static class PropertiesBindingTestConfig {
    }

    @Test
    void 鉴权RBAC与严格用户名和JSON重复键校验() throws Exception {
        mvc.perform(get("/gm/overview")).andExpect(status().isUnauthorized());
        mvc.perform(get("/gm/overview").header("Authorization", "Bearer " + BAD_NAME_TOKEN))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/gm/players/1001").header("X-Gm-Token", AUDIT_ONLY_TOKEN))
                .andExpect(status().isForbidden());

        // 概览拉取本地回环 Gateway /admin/zones
        mvc.perform(get("/gm/overview").header("Authorization", "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.mailEnabled").value(true))
                .andExpect(jsonPath("$.result.zonesAvailable").value(true))
                .andExpect(jsonPath("$.result.zones[0].zoneId").value(1))
                .andExpect(jsonPath("$.result.currencies.length()").value(4));
        assertThat(gateway.lastCall().uri()).isEqualTo("/admin/zones");
        assertThat(gateway.lastCall().header("X-Game-Admin-Token")).isEqualTo("gw-secret-key");
        assertThat(gateway.lastCall().header("X-Game-Operator")).isEqualTo("ops.admin");

        // 拒绝 JSON 重复键与未知字段
        String dupJson = "{\"clientRequestId\":\"" + UUID.randomUUID() + "\",\"clientRequestId\":\"" + UUID.randomUUID() + "\"}";
        mvc.perform(post("/gm/system-mail/drafts").header("X-Gm-Token", ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content(dupJson))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 网关管理写操作只转发名单里的方法与路径_下游的状态与正文原样带回() throws Exception {
        for (String[] refused : new String[][] {
                {"GET", "/admin/zones"}, {"POST", "/admin/rollbacks"}, {"POST", "/admin/zones/3/open?force=1"}, {"DELETE", "/admin/zones/0"},
                {"DELETE", "/admin/whitelist/3/.."}, {"DELETE", "/admin/whitelist/3/a%2Fb"}, {"DELETE", "/admin/whitelist/3/a%"},
                {"DELETE", "/admin/killswitch"}, {"PUT", "/admin/zones/3/../../recalls"}}) {
            forward(ADMIN_TOKEN, "{\"method\":\"" + refused[0] + "\",\"path\":\"" + refused[1] + "\"}").andExpect(status().isBadRequest());
        }
        forward(ADMIN_TOKEN, "{\"method\":\"POST\",\"path\":\"/admin/zones\",\"operator\":\"someone.else\"}").andExpect(status().isBadRequest());
        forward(AUDIT_ONLY_TOKEN, "{\"method\":\"POST\",\"path\":\"/admin/zones/3/open\"}").andExpect(status().isForbidden());
        assertThat(gateway.calls).isEmpty();

        gateway.answers = call -> Answer.json(412, "{\"error\":\"stale\"}");
        forward(ADMIN_TOKEN, "{\"method\":\"PUT\",\"path\":\"/admin/zones/3\",\"body\":{\"name\":\"S3\"},\"ifMatch\":\"\\\"7\\\"\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.status").value(412))
                .andExpect(jsonPath("$.result.body.error").value("stale"));
        LoopbackServer.Call call = gateway.lastCall();
        assertThat(call.method()).isEqualTo("PUT");
        assertThat(call.uri()).isEqualTo("/admin/zones/3");
        assertThat(call.header("If-Match")).isEqualTo("\"7\"");
        assertThat(call.header("X-Game-Operator")).isEqualTo("ops.admin");
        assertThat(mapper.readTree(call.body()).path("name").asText()).isEqualTo("S3");

        gateway.close();
        forward(ADMIN_TOKEN, "{\"method\":\"POST\",\"path\":\"/admin/zones/3/open\"}")
                .andExpect(status().isBadGateway());
    }

    private ResultActions forward(String token, String body) throws Exception {
        return mvc.perform(post("/gm/gateway/admin").header("X-Gm-Token", token).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    void 个人邮件_活动邮件_玩家GM与战斗剧本审核端到端流程() throws Exception {
        // 1. 活动邮件两阶段拟稿 + 发送
        String campaignBody = """
                {
                  "clientRequestId": "%s",
                  "title": "开服活动奖励",
                  "body": "感谢参与",
                  "reason": "S1活动发奖",
                  "validDays": 7,
                  "currencies": [{"currencyType": 1, "amount": "500"}],
                  "recipientPlayerIds": ["1002", "1001", "1002"]
                }
                """.formatted(UUID.randomUUID());
        String draftResp = mvc.perform(post("/gm/mail-campaigns/drafts").header("X-Gm-Token", ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content(campaignBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.status").value("DRAFT"))
                .andExpect(jsonPath("$.result.request.totalRecipients").value(2))
                .andReturn().getResponse().getContentAsString();
        String campaignCmdId = mapper.readTree(draftResp).path("result").path("id").asText();

        mvc.perform(post("/gm/mail-campaigns/commands/" + campaignCmdId + "/send").header("X-Gm-Token", ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.status").value("DELIVERED"))
                .andExpect(jsonPath("$.result.result.sealed").value(true));

        // 2. 在线玩家 GM 命令两阶段拟稿 + 发送
        String playerCmdBody = """
                {
                  "clientRequestId": "%s",
                  "playerId": "1001",
                  "operation": "player.level",
                  "arguments": {"level": 60},
                  "reason": "测试调级"
                }
                """.formatted(UUID.randomUUID());
        String pDraft = mvc.perform(post("/gm/player-commands/drafts").header("X-Gm-Token", ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content(playerCmdBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.operation").value("player.level"))
                .andReturn().getResponse().getContentAsString();
        String pCmdId = mapper.readTree(pDraft).path("result").path("id").asText();

        mvc.perform(post("/gm/player-commands/" + pCmdId + "/send").header("X-Gm-Token", ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.status").value("EXECUTED"))
                .andExpect(jsonPath("$.result.result.executed").value(true));

        // 3. 战斗剧本待审列表与审核
        mvc.perform(get("/gm/battle-scripts/pending").header("X-Gm-Token", ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.scripts[0].scriptId").value("7001"));

        mvc.perform(post("/gm/battle-scripts/7001/review").header("X-Gm-Token", ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRevision\":1,\"approve\":true,\"reason\":\"ok\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.reviewState").value("BATTLE_SCRIPT_REVIEW_APPROVED"));
    }

    private static final class FakeGmGamePort implements GmGamePort {
        private final ObjectMapper mapper;

        FakeGmGamePort(ObjectMapper mapper) {
            this.mapper = mapper;
        }

        @Override
        public boolean mailEnabled() {
            return true;
        }

        @Override
        public boolean playerCommandsEnabled() {
            return true;
        }

        @Override
        public boolean battleScriptReviewEnabled() {
            return true;
        }

        @Override
        public ArrayNode currencyTypes() {
            return GmGamePort.defaultCurrencyTypes(mapper);
        }

        @Override
        public boolean supportsCurrency(int currencyType) {
            return GmGamePort.isKnownCurrency(currencyType);
        }

        @Override
        public ObjectNode player(String playerId) {
            ObjectNode out = mapper.createObjectNode().put("playerId", playerId).put("found", true).put("sessionFound", true);
            out.putObject("session").put("state", "SESSION_STATE_ONLINE").put("sceneNodeId", "1");
            return out;
        }

        @Override
        public ObjectNode sendMail(ObjectNode frozenRequest) {
            return mapper.createObjectNode().put("mailId", "5001").put("duplicated", false);
        }

        @Override
        public ObjectNode sendSystemMail(ObjectNode frozenRequest) {
            return mapper.createObjectNode().put("mailId", "5002").put("duplicated", false);
        }

        @Override
        public ObjectNode sendMailCampaign(ObjectNode frozenCampaign) {
            return mapper.createObjectNode().put("mailId", "5003").put("sealed", true);
        }

        @Override
        public ObjectNode sendPlayerCommand(ObjectNode frozenRequest) {
            return mapper.createObjectNode().put("commandId", frozenRequest.path("requestId").asText()).put("executed", true);
        }

        @Override
        public ObjectNode listPendingBattleScripts(int limit) {
            ObjectNode out = mapper.createObjectNode();
            out.putArray("scripts").addObject().put("scriptId", "7001").put("revision", 1);
            return out;
        }

        @Override
        public ObjectNode reviewBattleScript(long scriptId, int revision, boolean approve, String reviewer, String reason) {
            return mapper.createObjectNode()
                    .put("scriptId", Long.toString(scriptId))
                    .put("reviewState", approve ? "BATTLE_SCRIPT_REVIEW_APPROVED" : "BATTLE_SCRIPT_REVIEW_REJECTED")
                    .put("idempotent", false);
        }
    }
}
