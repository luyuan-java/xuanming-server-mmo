package com.game.gm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Web GM 后台 REST 入口：概览、玩家查询、个人/全服/活动邮件两阶段发放、战斗剧本审核、网关管理写操作，
 * 以及各类命令共用的批准、驳回与撤回。
 */
@RestController
@RequestMapping(value = "/gm", produces = "application/json;charset=UTF-8")
public class GmController extends GmRestSupport {

    private static final Logger log = LoggerFactory.getLogger(GmController.class);
    private static final String ID = "[1-9][0-9]{0,18}";
    /**
     * 单人就能做的网关管理写操作：区服目录、注册闸口、白名单、公告与熔断开关。只转发这张名单里的方法与路径。
     * 路径里的百分号编码不许拼出斜杠、反斜杠或点，免得改写到名单外的路径。
     */
    private static final List<Pattern> GATEWAY_WRITES = List.of(
            Pattern.compile("POST /admin/zones"),
            Pattern.compile("(PUT|DELETE) /admin/zones/" + ID),
            Pattern.compile("POST /admin/zones/" + ID + "/(maintenance|open|create-role/close|create-role/open)"),
            Pattern.compile("PUT /admin/zones/" + ID + "/role-capacity"),
            Pattern.compile("POST /admin/whitelist"),
            Pattern.compile("DELETE /admin/whitelist/" + ID + "/(?!\\.{1,2}$)(?!.*%(?i:2F|5C|2E))(?:[A-Za-z0-9._~@:-]|%[0-9A-Fa-f]{2}){1,320}"),
            Pattern.compile("POST /admin/announcements"),
            Pattern.compile("DELETE /admin/announcements/" + ID),
            Pattern.compile("PUT /admin/killswitch"),
            Pattern.compile("DELETE /admin/killswitch\\?pattern=(?:[A-Za-z0-9_.$/*-]|%[0-9A-Fa-f]{2}){1,320}"));
    private static final Duration GATEWAY_READ_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration GATEWAY_WRITE_TIMEOUT = Duration.ofSeconds(8);
    private static final Set<String> DRAFT_FIELDS = Set.of("clientRequestId", "playerId", "title", "body", "reason",
            "currencyType", "currencyAmount", "itemConfigId", "itemCount", "currencies", "items", "validDays");
    private static final Set<String> SYSTEM_MAIL_FIELDS = Set.of("clientRequestId", "title", "body", "reason", "validDays");
    private static final Set<String> CAMPAIGN_FIELDS = Set.of("clientRequestId", "title", "body", "reason",
            "currencies", "items", "recipientPlayerIds", "validDays");
    private static final Set<String> REVIEW_SCRIPT_FIELDS = Set.of("expectedRevision", "approve", "reason");
    private static final Set<String> CURRENCY_ENTRY_FIELDS = Set.of("currencyType", "amount");
    private static final Set<String> ITEM_ENTRY_FIELDS = Set.of("configId", "count");
    private static final int CAMPAIGN_MAX_BODY_BYTES = 512 * 1024;
    private static final int MAX_CURRENCIES = 4;
    private static final int MAX_ITEMS = 16;
    private static final int MAX_TOTAL_ITEM_COUNT = 4096;

    private final GmAdminAuth auth;
    private final GmGamePort port;
    private final GmCommandJournal journal;
    private final GmHttp http;

    public GmController(ObjectMapper json, GmAdminAuth auth, GmGamePort port, GmCommandJournal journal, GmHttp http) {
        super(json);
        this.auth = auth;
        this.port = port;
        this.journal = journal;
        this.http = http;
    }

    @GetMapping("/overview")
    public String overview(HttpServletRequest req) {
        GmAdminAuth.Principal principal = auth.authenticate(req);
        if (!principal.isPermittedAny(GmAdminAuth.ALL_PERMISSIONS)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有此 GM 操作权限");
        }
        ObjectNode result = json.createObjectNode()
                .put("dualControl", journal.dualControlRequired())
                .put("mailEnabled", port.mailEnabled())
                .put("battleScriptReviewEnabled", port.battleScriptReviewEnabled());
        ArrayNode currencies = port.currencyTypes();
        result.set("currencies", currencies != null ? currencies : json.createArrayNode());
        result.putArray("zones");
        if (principal.isPermitted("gm:zone:read")) {
            JsonNode zones = zones(principal.username());
            result.put("zonesAvailable", zones != null);
            if (zones != null) {
                result.set("zones", zones);
            }
        }
        return ok(result);
    }

    /** 区服目录；读不到时为空，概览的其余部分照常给。 */
    private JsonNode zones(String operator) {
        try {
            GmHttp.Reply reply = http.send(http.gatewayRequest("/admin/zones", operator).GET().build(), GATEWAY_READ_TIMEOUT);
            if (reply.status() == 200 && json.readTree(reply.body()) instanceof ArrayNode zones) {
                return zones;
            }
            log.warn("Zone directory read was refused status={}", reply.status());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            log.warn("Zone directory read failed", e);
        }
        return null;
    }

    /**
     * 网关管理面写操作的唯一人用入口：口令留在服务端，操作人取登录身份，运营数据服务据此写自己的操作日志。
     * 下游的状态码与正文原样带回。区服整体编辑要核对版本号，经 {@code ifMatch} 带过去。
     */
    @PostMapping("/gateway/admin")
    public String gatewayAdmin(HttpServletRequest req, @RequestBody String body) {
        String operator = auth.require(req, "gm:gateway:write");
        ObjectNode input = parse(body, DEFAULT_MAX_BODY_BYTES);
        fields(input, Set.of("method", "path", "body", "ifMatch"));
        String method = text(input, "method", 3, 6);
        String path = text(input, "path", 1, 400);
        if (GATEWAY_WRITES.stream().noneMatch(rule -> rule.matcher(method + " " + path).matches())) {
            bad("不支持的网关管理操作");
        }
        JsonNode payload = input.get("body");
        if (payload != null && !payload.isObject()) {
            bad("body 必须是对象");
        }
        HttpRequest.Builder request = http.gatewayRequest(path, operator).method(method, payload == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8));
        if (input.has("ifMatch")) {
            String etag = text(input, "ifMatch", 1, 64);
            if (!etag.matches("\"[A-Za-z0-9]+\"")) {
                bad("ifMatch 无效");
            }
            request.header("If-Match", etag);
        }
        GmHttp.Reply reply;
        try {
            reply = http.send(request.build(), GATEWAY_WRITE_TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "网关管理请求已取消，请刷新核对结果");
        } catch (IOException e) {
            log.warn("GM gateway admin write outcome unknown operator={} method={} path={}", operator, method, path, e);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "网关管理请求结果未知，请刷新核对后再决定是否重做");
        }
        log.info("GM gateway admin write operator={} method={} path={} status={}", operator, method, path, reply.status());
        ObjectNode result = json.createObjectNode().put("status", reply.status());
        try {
            result.set("body", reply.body().length == 0 ? json.nullNode() : json.readTree(reply.body()));
        } catch (IOException notJson) {
            result.put("body", new String(reply.body(), StandardCharsets.UTF_8));
        }
        return ok(result);
    }

    @GetMapping("/players/{playerId}")
    public String player(HttpServletRequest req, @PathVariable("playerId") String playerId) {
        auth.require(req, "gm:player:read");
        decimal(playerId, "玩家 ID");
        return ok(port.player(playerId));
    }

    @PostMapping("/mail/drafts")
    public String prepare(HttpServletRequest req, @RequestBody String body) {
        String actor = auth.require(req, "gm:mail:prepare");
        requireMailEnabled();
        ObjectNode input = parse(body, DEFAULT_MAX_BODY_BYTES);
        fields(input, DRAFT_FIELDS);
        String clientId = uuid(input);
        String playerId = decimal(text(input, "playerId", 1, 19), "玩家 ID");
        ObjectNode request = json.createObjectNode().put("senderKind", 1)
                .put("title", text(input, "title", 1, 128))
                .put("body", text(input, "body", 0, 4096))
                .put("validDays", integer(input, "validDays", 1, 30));
        request.set("attachments", buildAttachments(input, true));
        if (!port.player(playerId).path("found").asBoolean()) {
            bad("未找到目标玩家，请核对玩家 ID");
        }
        return ok(journal.prepare(actor, clientId, playerId, text(input, "reason", 1, 191), request));
    }

    @PostMapping("/mail/commands/{id}/send")
    public String send(HttpServletRequest req, @PathVariable("id") String id) {
        String actor = auth.require(req, "gm:mail:send");
        requireMailEnabled();
        decimal(id, "命令 ID");
        return ok(journal.send(id, actor, port::sendMail));
    }

    @GetMapping("/mail/commands")
    public String commands(HttpServletRequest req,
                           @RequestParam(name = "page", defaultValue = "1") int page,
                           @RequestParam(name = "pageSize", defaultValue = "50") int pageSize,
                           @RequestParam(name = "playerId", required = false) String playerId,
                           @RequestParam(name = "status", required = false) String status) {
        auth.require(req, "gm:audit:read");
        return ok(journal.list(page, pageSize, playerId, status));
    }

    @GetMapping("/mail/commands/{id}")
    public String command(HttpServletRequest req, @PathVariable("id") String id) {
        auth.require(req, "gm:audit:read");
        return ok(journal.get(decimal(id, "命令 ID"), "MAIL"));
    }

    @GetMapping("/mail/commands/{id}/audit")
    public String commandAudit(HttpServletRequest req, @PathVariable("id") String id) {
        auth.require(req, "gm:audit:read");
        return ok(journal.auditHistory(decimal(id, "命令 ID"), "MAIL"));
    }

    @PostMapping("/system-mail/drafts")
    public String prepareSystemMail(HttpServletRequest req, @RequestBody String body) {
        String actor = auth.require(req, "gm:system-mail:prepare");
        requireMailEnabled();
        ObjectNode input = parse(body, DEFAULT_MAX_BODY_BYTES);
        fields(input, SYSTEM_MAIL_FIELDS);
        String clientId = uuid(input);
        ObjectNode request = json.createObjectNode().put("senderKind", 1)
                .put("title", text(input, "title", 1, 128))
                .put("body", text(input, "body", 0, 4096))
                .put("validDays", integer(input, "validDays", 1, 30));
        return ok(journal.prepareSystemMail(actor, clientId, text(input, "reason", 1, 191), request));
    }

    @PostMapping("/system-mail/commands/{id}/send")
    public String sendSystemMail(HttpServletRequest req, @PathVariable("id") String id) {
        String actor = auth.require(req, "gm:system-mail:send");
        requireMailEnabled();
        return ok(journal.sendSystemMail(decimal(id, "命令 ID"), actor, port::sendSystemMail));
    }

    @GetMapping("/system-mail/commands")
    public String systemMailCommands(HttpServletRequest req,
                                     @RequestParam(name = "page", defaultValue = "1") int page,
                                     @RequestParam(name = "pageSize", defaultValue = "50") int pageSize,
                                     @RequestParam(name = "status", required = false) String status) {
        auth.require(req, "gm:audit:read");
        return ok(journal.listSystemMails(page, pageSize, status));
    }

    @GetMapping("/system-mail/commands/{id}")
    public String systemMailCommand(HttpServletRequest req, @PathVariable("id") String id) {
        auth.require(req, "gm:audit:read");
        return ok(journal.get(decimal(id, "命令 ID"), "SYSTEM_MAIL"));
    }

    @GetMapping("/system-mail/commands/{id}/audit")
    public String systemMailAudit(HttpServletRequest req, @PathVariable("id") String id) {
        auth.require(req, "gm:audit:read");
        return ok(journal.auditHistory(decimal(id, "命令 ID"), "SYSTEM_MAIL"));
    }

    @PostMapping("/mail-campaigns/drafts")
    public String prepareMailCampaign(HttpServletRequest req, @RequestBody String body) {
        String actor = auth.require(req, "gm:system-mail:prepare");
        requireMailEnabled();
        ObjectNode input = parse(body, CAMPAIGN_MAX_BODY_BYTES);
        fields(input, CAMPAIGN_FIELDS);
        String clientId = uuid(input);
        JsonNode rawRecipients = input.get("recipientPlayerIds");
        if (rawRecipients == null || !rawRecipients.isArray() || rawRecipients.isEmpty()
                || rawRecipients.size() > MailCampaignManifest.MAX_WEB_RECIPIENTS * 2) {
            bad("收件人名单必须是非空玩家 ID 数组，且去重后不超过 " + MailCampaignManifest.MAX_WEB_RECIPIENTS + " 人");
        }
        List<String> recipientIds = new ArrayList<>(rawRecipients.size());
        for (JsonNode item : rawRecipients) {
            if (!item.isTextual()) {
                bad("收件人玩家 ID 必须是十进制字符串");
            }
            recipientIds.add(item.textValue());
        }
        MailCampaignManifest.Plan plan;
        try {
            plan = MailCampaignManifest.build(recipientIds);
        } catch (IllegalArgumentException e) {
            bad(e.getMessage());
            return null;
        }
        ObjectNode mail = json.createObjectNode().put("senderKind", 1)
                .put("title", text(input, "title", 1, 128))
                .put("body", text(input, "body", 0, 4096))
                .put("validDays", integer(input, "validDays", 1, 30))
                .put("expectedRecipientCount", Integer.toString(plan.recipientCount()))
                .put("expectedShardCount", plan.shards().size())
                .put("manifestHash", plan.manifestHash());
        mail.set("attachments", buildAttachments(input, false));
        ObjectNode campaign = json.createObjectNode();
        campaign.set("mail", mail);
        ArrayNode shardsNode = campaign.putArray("shards");
        for (List<String> shard : plan.shards()) {
            ArrayNode shardArray = shardsNode.addArray();
            shard.forEach(shardArray::add);
        }
        return ok(journal.prepareMailCampaign(actor, clientId, text(input, "reason", 1, 191), campaign));
    }

    @PostMapping("/mail-campaigns/commands/{id}/send")
    public String sendMailCampaign(HttpServletRequest req, @PathVariable("id") String id) {
        String actor = auth.require(req, "gm:system-mail:send");
        requireMailEnabled();
        return ok(journal.sendMailCampaign(decimal(id, "命令 ID"), actor, port::sendMailCampaign));
    }

    @GetMapping("/mail-campaigns/commands")
    public String mailCampaignCommands(HttpServletRequest req,
                                       @RequestParam(name = "page", defaultValue = "1") int page,
                                       @RequestParam(name = "pageSize", defaultValue = "50") int pageSize,
                                       @RequestParam(name = "status", required = false) String status) {
        auth.require(req, "gm:audit:read");
        return ok(journal.listMailCampaigns(page, pageSize, status));
    }

    @GetMapping("/mail-campaigns/commands/{id}")
    public String mailCampaignCommand(HttpServletRequest req, @PathVariable("id") String id) {
        auth.require(req, "gm:audit:read");
        return ok(journal.get(decimal(id, "命令 ID"), "MAIL_CAMPAIGN"));
    }

    @GetMapping("/mail-campaigns/commands/{id}/audit")
    public String mailCampaignAudit(HttpServletRequest req, @PathVariable("id") String id) {
        auth.require(req, "gm:audit:read");
        return ok(journal.auditHistory(decimal(id, "命令 ID"), "MAIL_CAMPAIGN"));
    }

    @GetMapping("/battle-scripts/pending")
    public String pendingBattleScripts(HttpServletRequest req,
                                       @RequestParam(name = "limit", defaultValue = "20") int limit) {
        auth.require(req, "gm:battle-script:review");
        if (!port.battleScriptReviewEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "战斗剧本审核通道未配置");
        }
        return ok(port.listPendingBattleScripts(limit));
    }

    @PostMapping("/battle-scripts/{scriptId}/review")
    public String reviewBattleScript(HttpServletRequest req, @PathVariable("scriptId") String scriptId, @RequestBody String body) {
        String actor = auth.require(req, "gm:battle-script:review");
        if (!port.battleScriptReviewEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "战斗剧本审核通道未配置");
        }
        decimal(scriptId, "剧本 ID");
        ObjectNode input = parse(body, DEFAULT_MAX_BODY_BYTES);
        fields(input, REVIEW_SCRIPT_FIELDS);
        int expectedRevision = integer(input, "expectedRevision", 1, Integer.MAX_VALUE);
        JsonNode approveNode = input.get("approve");
        if (approveNode == null || !approveNode.isBoolean()) {
            bad("approve 必须是布尔值");
        }
        boolean approve = approveNode.booleanValue();
        String reason = input.hasNonNull("reason") ? text(input, "reason", 0, 191) : "";
        return ok(port.reviewBattleScript(Long.parseLong(scriptId), expectedRevision, approve, actor, reason));
    }

    private void requireMailEnabled() {
        if (!port.mailEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "邮件服务未配置，暂不能发放");
        }
    }

    private ObjectNode buildAttachments(ObjectNode input, boolean allowLegacyFlat) {
        ObjectNode attachments = json.createObjectNode();
        boolean hasCurrencyArray = input.hasNonNull("currencies");
        boolean hasItemArray = input.hasNonNull("items");
        boolean hasFlatCurrency = allowLegacyFlat && input.hasNonNull("currencyAmount") && !input.path("currencyAmount").asText().isBlank();
        boolean hasFlatItem = allowLegacyFlat && (input.hasNonNull("itemConfigId") || input.hasNonNull("itemCount"));
        if (hasCurrencyArray && (hasFlatCurrency || (allowLegacyFlat && input.hasNonNull("currencyType")))) {
            bad("货币附件不能同时混用数组和单字段格式");
        }
        if (hasItemArray && hasFlatItem) {
            bad("物品附件不能同时混用数组和单字段格式");
        }
        int currencyCount = 0;
        if (hasCurrencyArray) {
            JsonNode node = input.get("currencies");
            if (!node.isArray() || node.size() > MAX_CURRENCIES) {
                bad("货币附件数组格式非法或超过 4 种上限");
            }
            Set<Integer> seen = new HashSet<>();
            ArrayNode out = null;
            for (JsonNode entry : node) {
                if (!(entry instanceof ObjectNode obj)) {
                    bad("货币附件项必须是对象");
                    return null;
                }
                obj.fieldNames().forEachRemaining(k -> {
                    if (!CURRENCY_ENTRY_FIELDS.contains(k)) {
                        bad("货币附件存在未知字段");
                    }
                });
                int currencyType = integer(obj, "currencyType", 0, Integer.MAX_VALUE);
                if (!port.supportsCurrency(currencyType)) {
                    bad("未知币种");
                }
                if (!seen.add(currencyType)) {
                    bad("货币附件不能包含重复币种");
                }
                String amount = decimal(text(obj, "amount", 1, 19), "货币数量");
                if (out == null) {
                    out = attachments.putArray("currencies");
                }
                out.addObject().put("currencyType", currencyType).put("amount", amount);
                currencyCount++;
            }
        } else if (hasFlatCurrency) {
            String amount = decimal(text(input, "currencyAmount", 1, 19), "货币数量");
            int currencyType = input.hasNonNull("currencyType") ? integer(input, "currencyType", 0, Integer.MAX_VALUE) : 0;
            if (!port.supportsCurrency(currencyType)) {
                bad("未知币种");
            }
            attachments.putArray("currencies").addObject().put("currencyType", currencyType).put("amount", amount);
            currencyCount = 1;
        }
        int itemEntries = 0;
        int totalItems = 0;
        if (hasItemArray) {
            JsonNode node = input.get("items");
            if (!node.isArray() || node.size() > MAX_ITEMS) {
                bad("物品附件数组格式非法或超过 16 种上限");
            }
            Set<Integer> seen = new HashSet<>();
            ArrayNode out = null;
            for (JsonNode entry : node) {
                if (!(entry instanceof ObjectNode obj)) {
                    bad("物品附件项必须是对象");
                    return null;
                }
                obj.fieldNames().forEachRemaining(k -> {
                    if (!ITEM_ENTRY_FIELDS.contains(k)) {
                        bad("物品附件存在未知字段");
                    }
                });
                int configId = integer(obj, "configId", 1, Integer.MAX_VALUE);
                if (!seen.add(configId)) {
                    bad("物品附件不能包含重复配置 ID");
                }
                int count = integer(obj, "count", 1, MAX_TOTAL_ITEM_COUNT);
                totalItems += count;
                if (totalItems > MAX_TOTAL_ITEM_COUNT) {
                    bad("单封邮件物品总数不能超过 4096");
                }
                if (out == null) {
                    out = attachments.putArray("items");
                }
                out.addObject().put("configId", configId).put("count", count);
                itemEntries++;
            }
        } else if (hasFlatItem) {
            attachments.putArray("items")
                    .addObject()
                    .put("configId", integer(input, "itemConfigId", 1, Integer.MAX_VALUE))
                    .put("count", integer(input, "itemCount", 1, MAX_TOTAL_ITEM_COUNT));
            itemEntries = 1;
        }
        if (currencyCount == 0 && itemEntries == 0) {
            bad("至少填写一种货币或物品附件");
        }
        return attachments;
    }

    // ------------------------------------------------------------------ 双人复核：各类命令共用

    @PostMapping("/commands/{id}/approve")
    public String approveCommand(@PathVariable("id") String id, HttpServletRequest req) {
        return ok(journal.approve(id, reviewer(req, id)));
    }

    @PostMapping("/commands/{id}/reject")
    public String rejectCommand(@PathVariable("id") String id, @RequestBody(required = false) String rawBody,
                                HttpServletRequest req) {
        String operator = reviewer(req, id);
        String reason = "rejected";
        if (rawBody != null && !rawBody.isBlank()) {
            ObjectNode input = parse(rawBody, DEFAULT_MAX_BODY_BYTES);
            fields(input, Set.of("reason"));
            reason = text(input, "reason", 1, 191);
        }
        return ok(journal.reject(id, operator, reason));
    }

    @PostMapping("/commands/{id}/withdraw")
    public String withdrawCommand(@PathVariable("id") String id, HttpServletRequest req) {
        GmAdminAuth.Principal principal = auth.authenticate(req);
        return ok(journal.withdraw(decimal(id, "命令 ID"), principal.username()));
    }

    /** 复核权限按这条命令自己的类型查：能批邮件的人不能顺带批退款。 */
    private String reviewer(HttpServletRequest req, String id) {
        auth.authenticate(req);
        ObjectNode command = journal.get(decimal(id, "命令 ID"));
        String type = command.path("commandType").asText();
        return auth.require(req, switch (type) {
            case "MAIL" -> "gm:mail:approve";
            case "SYSTEM_MAIL", "MAIL_CAMPAIGN" -> "gm:system-mail:approve";
            case "PLAYER" -> "gm:player:approve";
            case "OPS" -> GmOpsCatalog.permission(command.path("target").asText(), "approve");
            default -> throw new IllegalStateException("Unknown command type " + type);
        });
    }
}
