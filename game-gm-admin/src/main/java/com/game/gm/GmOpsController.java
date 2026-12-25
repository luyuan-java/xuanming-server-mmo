package com.game.gm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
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
 * 运维命令入口：目录、预览、起草、发起人发送与查询。批准、驳回、撤回和其余命令共用 {@code /gm/commands/{id}/…}。
 * 每个下游一组权限 {@code gm:<下游>:read|prepare|approve}。
 */
@RestController
@RequestMapping(value = "/gm/ops", produces = "application/json;charset=UTF-8")
public class GmOpsController extends GmRestSupport {

    private static final int MAX_REASON = 191;

    private final GmAdminAuth auth;
    private final GmOpsDownstream downstream;
    private final GmCommandJournal journal;

    public GmOpsController(ObjectMapper json, GmAdminAuth auth, GmOpsDownstream downstream, GmCommandJournal journal) {
        super(json);
        this.auth = auth;
        this.downstream = downstream;
        this.journal = journal;
    }

    /** 当前登录人看得到的下游、通道开没开、每条命令收哪些参数。 */
    @GetMapping("/catalog")
    public String catalog(HttpServletRequest req) {
        GmAdminAuth.Principal principal = auth.authenticate(req);
        ObjectNode result = json.createObjectNode().put("dualControl", journal.dualControlRequired());
        ArrayNode targets = result.putArray("targets");
        for (String target : GmOpsCatalog.TARGETS) {
            if (!principal.isPermitted(GmOpsCatalog.permission(target, "read"))) {
                continue;
            }
            ArrayNode commands = targets.addObject().put("name", target).put("enabled", downstream.enabled(target)).putArray("commands");
            for (GmOpsCatalog.Command command : GmOpsCatalog.COMMANDS) {
                if (command.target().equals(target)) {
                    ArrayNode fields = commands.addObject().put("name", command.name()).put("retryable", command.retryable())
                            .put("preview", command.preview()).putArray("fields");
                    command.fields().stream().sorted().forEach(fields::add);
                }
            }
        }
        return ok(result);
    }

    /** 演练：直接调下游的只读模式，不进流水、不要批准记录。起草前用它拿计划摘要。 */
    @PostMapping("/preview")
    public String preview(HttpServletRequest req, @RequestBody String rawBody) {
        auth.authenticate(req);
        ObjectNode input = parse(rawBody, DEFAULT_MAX_BODY_BYTES);
        fields(input, Set.of("target", "command", "body", "reason"));
        GmOpsCatalog.Command command = command(input);
        String operator = auth.require(req, GmOpsCatalog.permission(command.target(), "read"));
        String reason = input.has("reason") ? reason(input) : "preview";
        return ok(preview(command, content(command, input).put("operator", operator).put("reason", reason)));
    }

    /** 起草：命令与参数按目录核对，操作人、原因、时刻与请求号由服务端填；草稿冻结后不可改。 */
    @PostMapping("/drafts")
    public String prepare(HttpServletRequest req, @RequestBody String rawBody) {
        auth.authenticate(req);
        ObjectNode input = parse(rawBody, DEFAULT_MAX_BODY_BYTES);
        fields(input, Set.of("clientRequestId", "target", "command", "body", "reason"));
        GmOpsCatalog.Command command = command(input);
        String operator = auth.require(req, GmOpsCatalog.permission(command.target(), "prepare"));
        String clientRequestId = uuid(input);
        String reason = reason(input);
        ObjectNode content = content(command, input);
        requireEnabled(command.target());
        downstream.check(command, content.deepCopy().put("operator", operator).put("reason", reason));
        return ok(journal.prepareOps(operator, clientRequestId, reason, content));
    }

    @PostMapping("/commands/{id}/send")
    public String send(HttpServletRequest req, @PathVariable("id") String id) {
        auth.authenticate(req);
        GmOpsCatalog.Command command = journaled(journal.get(decimal(id, "命令 ID"), "OPS"));
        String operator = auth.require(req, GmOpsCatalog.permission(command.target(), "prepare"));
        requireEnabled(command.target());
        return ok(journal.sendOps(id, operator, frozen -> downstream.execute(command, frozen)));
    }

    /** 批准之前按冻结的参数重新演练一遍：批准人看到的是现在的结果，不是起草那一刻的。 */
    @PostMapping("/commands/{id}/preview")
    public String previewCommand(HttpServletRequest req, @PathVariable("id") String id) {
        auth.authenticate(req);
        ObjectNode view = journal.get(decimal(id, "命令 ID"), "OPS");
        GmOpsCatalog.Command command = journaled(view);
        auth.require(req, GmOpsCatalog.permission(command.target(), "read"));
        return ok(preview(command, (ObjectNode) view.get("request")));
    }

    @GetMapping("/commands")
    public String commands(HttpServletRequest req,
                           @RequestParam(name = "page", defaultValue = "1") int page,
                           @RequestParam(name = "pageSize", defaultValue = "50") int pageSize,
                           @RequestParam(name = "status", required = false) String status) {
        auth.require(req, "gm:audit:read");
        return ok(journal.listOps(page, pageSize, status));
    }

    @GetMapping("/commands/{id}")
    public String command(HttpServletRequest req, @PathVariable("id") String id) {
        auth.require(req, "gm:audit:read");
        return ok(journal.get(decimal(id, "命令 ID"), "OPS"));
    }

    @GetMapping("/commands/{id}/audit")
    public String commandAudit(HttpServletRequest req, @PathVariable("id") String id) {
        auth.require(req, "gm:audit:read");
        return ok(journal.auditHistory(decimal(id, "命令 ID"), "OPS"));
    }

    // ------------------------------------------------------------------ 处置前要看的现状

    /** 商城人工待办：订单、退款、寄售三类各自翻页。 */
    @GetMapping("/mall/manual")
    public String mallManual(HttpServletRequest req,
                             @RequestParam(name = "afterOrderId", defaultValue = "") String afterOrderId,
                             @RequestParam(name = "afterListingId", defaultValue = "") String afterListingId,
                             @RequestParam(name = "afterRefundCursor", defaultValue = "") String afterRefundCursor,
                             @RequestParam(name = "limit", defaultValue = "50") int limit) {
        reader(req, "mall");
        pageSize(limit);
        for (String cursor : List.of(afterOrderId, afterListingId, afterRefundCursor)) {
            if (!cursor.matches("[A-Za-z0-9:_-]{0,128}")) {
                bad("翻页游标无效");
            }
        }
        return ok(downstream.mallRead("manual/list", json.createObjectNode().put("afterOrderId", afterOrderId)
                .put("afterListingId", afterListingId).put("afterRefundCursor", afterRefundCursor).put("limit", limit)));
    }

    @GetMapping("/mall/orders/{orderId}")
    public String mallOrder(HttpServletRequest req, @PathVariable("orderId") String orderId) {
        reader(req, "mall");
        if (!orderId.matches("[A-Za-z0-9_-]{1,64}")) {
            bad("订单号无效");
        }
        return ok(downstream.mallRead("order-view", json.createObjectNode().put("orderId", orderId)));
    }

    @GetMapping("/mall/skus")
    public String mallSkus(HttpServletRequest req,
                           @RequestParam(name = "afterSkuId", defaultValue = "0") long afterSkuId,
                           @RequestParam(name = "limit", defaultValue = "50") int limit) {
        reader(req, "mall");
        pageSize(limit);
        if (afterSkuId < 0) {
            bad("翻页游标无效");
        }
        return ok(downstream.mallRead("skus/list", json.createObjectNode().put("afterSkuId", afterSkuId).put("limit", limit)));
    }

    /** 转人工的交易合同，最早转人工的在前。 */
    @GetMapping("/trade/contracts")
    public String tradeContracts(HttpServletRequest req,
                                 @RequestParam(name = "afterUpdatedMs", defaultValue = "0") long afterUpdatedMs,
                                 @RequestParam(name = "afterCommerceId", defaultValue = "0") long afterCommerceId,
                                 @RequestParam(name = "limit", defaultValue = "50") int limit) {
        String operator = reader(req, "trade");
        pageSize(limit);
        if (afterUpdatedMs < 0 || afterCommerceId < 0) {
            bad("翻页游标无效");
        }
        return ok(downstream.manualContracts(operator, afterUpdatedMs, afterCommerceId, limit));
    }

    @GetMapping("/trade/contracts/{commerceId}")
    public String tradeContract(HttpServletRequest req, @PathVariable("commerceId") String commerceId) {
        String operator = reader(req, "trade");
        return ok(downstream.manualContract(operator, Long.parseLong(decimal(commerceId, "合同号"))));
    }

    /** 过了截止还没有终局的成局，按局号翻页；{@code refusal} 为空的才能作废。 */
    @GetMapping("/match/formations")
    public String strandedFormations(HttpServletRequest req,
                                     @RequestParam(name = "afterBattleId", defaultValue = "0") long afterBattleId,
                                     @RequestParam(name = "limit", defaultValue = "50") int limit) {
        reader(req, "match");
        pageSize(limit);
        if (afterBattleId < 0) {
            bad("翻页游标无效");
        }
        return ok(downstream.strandedFormations(afterBattleId, limit));
    }

    @GetMapping("/match/formations/{battleId}")
    public String strandedFormation(HttpServletRequest req, @PathVariable("battleId") String battleId) {
        String operator = reader(req, "match");
        return ok(downstream.strandedFormation(operator, Long.parseLong(decimal(battleId, "对局号"))));
    }

    @GetMapping("/data/jobs/{jobId}")
    public String dataJob(HttpServletRequest req, @PathVariable("jobId") String jobId) {
        String operator = reader(req, "data");
        return ok(downstream.opsJob(operator, decimal(jobId, "作业号")));
    }

    // ------------------------------------------------------------------ 小件

    private ObjectNode preview(GmOpsCatalog.Command command, ObjectNode frozen) {
        if (!command.preview()) {
            bad("这条命令没有预览");
        }
        requireEnabled(command.target());
        return downstream.preview(command, frozen);
    }

    private String reader(HttpServletRequest req, String target) {
        String operator = auth.require(req, GmOpsCatalog.permission(target, "read"));
        requireEnabled(target);
        return operator;
    }

    private void requireEnabled(String target) {
        if (!downstream.enabled(target)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "该下游的管理通道未配置");
        }
    }

    private static GmOpsCatalog.Command command(ObjectNode input) {
        return GmOpsCatalog.find(text(input, "target", 1, 32), text(input, "command", 1, 64))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "未知的运营处置命令"));
    }

    /** 流水里的申请对应哪条命令；目录里已经没有的一律拒绝。 */
    private static GmOpsCatalog.Command journaled(ObjectNode view) {
        JsonNode request = view.path("request");
        return GmOpsCatalog.find(request.path("target").asText(), request.path("command").asText())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "这条申请的命令已不受支持"));
    }

    /** 要冻结的内容：哪条命令、结果未知后能不能重试、发起人填的参数。 */
    private ObjectNode content(GmOpsCatalog.Command command, ObjectNode input) {
        if (!(input.get("body") instanceof ObjectNode body)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "body 必须是对象");
        }
        body.fieldNames().forEachRemaining(name -> {
            if (!command.fields().contains(name)) {
                bad("命令不接受字段 " + name);
            }
        });
        ObjectNode content = json.createObjectNode().put("target", command.target()).put("command", command.name())
                .put("retryable", command.retryable());
        content.set("body", body);
        return content;
    }

    private static String reason(ObjectNode input) {
        String reason = text(input, "reason", 1, MAX_REASON);
        if (reason.codePoints().anyMatch(Character::isISOControl)) {
            bad("原因不能带换行或控制字符");
        }
        // 下游里最严的上限是交易的 191 字节：起草时就挡住，别等到批准之后才被拒绝
        if (reason.getBytes(StandardCharsets.UTF_8).length > MAX_REASON) {
            bad("原因最多 191 字节（约 63 个汉字）");
        }
        return reason;
    }

    private static void pageSize(int limit) {
        if (limit < 1 || limit > 100) {
            bad("每页条数须为 1 至 100");
        }
    }
}
