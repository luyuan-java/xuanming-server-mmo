package com.game.gm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.game.proto.common.base.AdminApproval;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** 管理库中的两阶段冻结命令账本与不可变审计日志；不持有游戏资产，绝不在数据库事务内执行网络调用。 */
public final class GmCommandJournal {

    private static final org.slf4j.Logger auditLog = org.slf4j.LoggerFactory.getLogger("game.audit.gm");

    public static final long PLAYER_DRAFT_TTL_MS = 300_000L;
    /** 双人复核申请 24 小时有效期（对齐 admin-identity-and-dual-control.md）。 */
    public static final long APPROVAL_EXPIRY_MS = 24L * 3600_000L;
    private static final int MAX_PAGE = 10_000;
    private static final int MAX_PAGE_SIZE = 100;
    private static final int CAMPAIGN_SAMPLE_LIMIT = 20;
    private static final long SENDING_LEASE_MS = 60_000L;
    private static final long CAMPAIGN_LEASE_MS = 120_000L;
    private static final List<String> FROZEN_MAIL_FIELDS = List.of(
            "requestId", "request_id", "expireMs", "expire_ms",
            "auth", "approval", "recipient_player_id", "campaignId", "campaign_id",
            "manifestGeneration", "manifest_generation");
    private static final Set<String> MAIL_STATUSES = Set.of("DRAFT", "APPROVED", "REJECTED_APPROVAL", "WITHDRAWN", "SENDING", "DELIVERED", "REJECTED", "UNKNOWN");
    private static final Set<String> PLAYER_STATUSES = Set.of("DRAFT", "APPROVED", "REJECTED_APPROVAL", "WITHDRAWN", "SENDING", "EXECUTED", "REJECTED", "UNKNOWN");

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final LongSupplier ids;
    private volatile boolean dualControlRequired;

    public GmCommandJournal withDualControlRequired(boolean required) {
        this.dualControlRequired = required;
        return this;
    }

    public boolean dualControlRequired() {
        return dualControlRequired;
    }

    public GmCommandJournal(JdbcTemplate jdbc, ObjectMapper mapper, PlatformTransactionManager manager) {
        this(jdbc, mapper, manager, Clock.systemUTC(), new SecureRandom()::nextLong);
    }

    GmCommandJournal(JdbcTemplate jdbc, ObjectMapper mapper, PlatformTransactionManager manager,
                     Clock clock, LongSupplier ids) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.tx = new TransactionTemplate(Objects.requireNonNull(manager, "manager"));
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public ObjectNode prepare(String operator, String clientRequestId, String playerId, String reason, ObjectNode input) {
        return prepareInternal(operator, clientRequestId, playerId, reason, input, "MAIL");
    }

    public ObjectNode prepareSystemMail(String operator, String clientRequestId, String reason, ObjectNode input) {
        return prepareInternal(operator, clientRequestId, "0", reason, input, "SYSTEM_MAIL");
    }

    public ObjectNode prepareMailCampaign(String operator, String clientRequestId, String reason, ObjectNode input) {
        return prepareInternal(operator, clientRequestId, "0", reason, input, "MAIL_CAMPAIGN");
    }

    public ObjectNode preparePlayerCommand(String operator, String clientRequestId, String playerId, String reason, ObjectNode input) {
        return prepareInternal(operator, clientRequestId, playerId, reason, input, "PLAYER");
    }

    /** 运维命令。{@code input} 恰好四项：target、command、retryable（结果未知后能不能重试）、body；参数由入口按目录核对。 */
    public ObjectNode prepareOps(String operator, String clientRequestId, String reason, ObjectNode input) {
        return prepareInternal(operator, clientRequestId, "0", reason, input, "OPS");
    }

    private ObjectNode prepareInternal(String operator, String clientRequestId, String playerId,
                                       String reason, ObjectNode input, String kind) {
        check(operator != null && !operator.isBlank() && bytes(operator).length <= 512, "操作者非法");
        check(clientRequestId != null && clientRequestId.matches("[A-Za-z0-9._:-]{1,128}"), "客户端幂等号非法");
        if (kind.equals("SYSTEM_MAIL") || kind.equals("MAIL_CAMPAIGN") || kind.equals("OPS")) {
            check("0".equals(playerId), "这类命令不绑定单个玩家");
        } else {
            check(playerId != null && playerId.matches("[1-9][0-9]{0,19}"), "玩家 ID 非法");
        }
        check(reason != null && !reason.isBlank() && reason.length() <= 1000, "操作原因非法");
        check(input != null, "命令内容不能为空");

        int days = 0;
        if (kind.equals("MAIL_CAMPAIGN")) {
            check(input.size() == 2 && input.get("mail") instanceof ObjectNode && input.get("shards") instanceof ArrayNode, "活动邮件草稿格式非法");
            ObjectNode mailInput = (ObjectNode) input.get("mail");
            ArrayNode shardsInput = (ArrayNode) input.get("shards");
            check(!shardsInput.isEmpty(), "活动名单分片不能为空");
            for (JsonNode shard : shardsInput) {
                check(shard.isArray() && !shard.isEmpty(), "活动名单分片格式非法");
            }
            days = validDays(mailInput);
            rejectFrozenFields(mailInput, true);
        } else if (kind.equals("MAIL") || kind.equals("SYSTEM_MAIL")) {
            days = validDays(input);
            rejectFrozenFields(input, kind.equals("SYSTEM_MAIL"));
            if (kind.equals("MAIL")) {
                check(!input.has("recipientPlayerId") || playerId.equals(input.path("recipientPlayerId").asText()), "玩家不一致");
            }
        } else if (kind.equals("OPS")) {
            check(input.size() == 4 && input.path("target").isTextual() && input.path("command").isTextual()
                    && input.path("retryable").isBoolean() && input.path("body").isObject(), "运维命令格式非法");
            check(!input.path("body").has("approval") && !input.path("body").has("auth"), "不得覆盖服务端冻结字段");
        } else {
            check(input.path("operation").isTextual() && input.path("arguments").isObject(), "玩家命令格式非法");
            check(!input.has("operator") && !input.has("reason") && !input.has("issuedAtMs") && !input.has("playerId"), "不得覆盖服务端冻结字段");
            rejectFrozenFields(input, true);
        }

        ObjectNode original = input.deepCopy();
        List<Row> previous = byKey(operator, clientRequestId);
        if (!previous.isEmpty()) {
            return replay(previous.get(0), playerId, reason, original, kind);
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            String id = nextId();
            long now = clock.millis();
            ObjectNode request = original.deepCopy();
            if (kind.equals("MAIL")) {
                request.remove("validDays");
                request.put("requestId", id)
                        .put("recipientPlayerId", playerId)
                        .put("expireMs", Long.toString(Math.addExact(now, days * 86_400_000L)));
            } else if (kind.equals("SYSTEM_MAIL")) {
                request.remove("validDays");
                request.put("requestId", id)
                        .put("expireMs", Long.toString(Math.addExact(now, days * 86_400_000L)));
            } else if (kind.equals("MAIL_CAMPAIGN")) {
                ObjectNode mailRequest = (ObjectNode) request.get("mail");
                mailRequest.remove("validDays");
                mailRequest.put("requestId", id)
                        .put("campaignId", id)
                        .put("manifestGeneration", "1")
                        .put("expireMs", Long.toString(Math.addExact(now, days * 86_400_000L)));
            } else {
                request.put("requestId", id)
                        .put("operator", operator)
                        .put("reason", reason)
                        .put("issuedAtMs", Long.toString(now));
                if (kind.equals("PLAYER")) {
                    request.put("playerId", playerId);
                }
            }
            try {
                return tx.execute(status -> {
                    long expiresAt = Math.addExact(now, APPROVAL_EXPIRY_MS);
                    jdbc.update("INSERT INTO gm_command (id,command_type,operator_name,expires_at_ms,client_request_id,player_id,reason,input_json,"
                                    + "request_json,status,attempt,created_ms,updated_ms) VALUES (?,?,?,?,?,?,?,?,?,'DRAFT',0,?,?)",
                            id, kind, bytes(operator), expiresAt, bytes(clientRequestId), playerId, reason,
                            original.toString(), request.toString(), now, now);
                    audit(id, operator, "DRAFT", 0, null, now);
                    return get(id);
                });
            } catch (DuplicateKeyException collision) {
                previous = byKey(operator, clientRequestId);
                if (!previous.isEmpty()) {
                    return replay(previous.get(0), playerId, reason, original, kind);
                }
            }
        }
        throw conflict("命令号冲突，请重新创建草稿");
    }

    public ObjectNode get(String id) {
        return row(id, false).view;
    }

    public ObjectNode get(String id, String kind) {
        check(id != null && id.matches("[1-9][0-9]{0,19}"), "命令 ID 非法");
        Row command = row(id, false);
        if (!kind.equals(command.view.path("commandType").asText())) {
            throw conflict("命令类型与操作入口不符");
        }
        return command.view;
    }

    public ObjectNode list(int page, int pageSize, String playerId, String status) {
        return list("MAIL", page, pageSize, playerId, status);
    }

    public ObjectNode listSystemMails(int page, int pageSize, String status) {
        return list("SYSTEM_MAIL", page, pageSize, null, status);
    }

    public ObjectNode listMailCampaigns(int page, int pageSize, String status) {
        return list("MAIL_CAMPAIGN", page, pageSize, null, status);
    }

    public ObjectNode listPlayerCommands(int page, int pageSize, String playerId, String status) {
        return list("PLAYER", page, pageSize, playerId, status);
    }

    public ObjectNode listOps(int page, int pageSize, String status) {
        return list("OPS", page, pageSize, null, status);
    }

    private ObjectNode list(String kind, int page, int pageSize, String playerId, String status) {
        check(page >= 1 && page <= MAX_PAGE, "页码须为 1 至 " + MAX_PAGE);
        check(pageSize >= 1 && pageSize <= MAX_PAGE_SIZE, "每页条数须为 1 至 " + MAX_PAGE_SIZE);
        StringBuilder where = new StringBuilder("WHERE command_type=?");
        List<Object> filterArgs = new ArrayList<>();
        filterArgs.add(kind);
        if (playerId != null && !playerId.isBlank()) {
            String trimmed = playerId.strip();
            check(trimmed.matches("[1-9][0-9]{0,19}"), "筛选玩家 ID 非法");
            where.append(" AND player_id=?");
            filterArgs.add(trimmed);
        }
        if (status != null && !status.isBlank()) {
            String trimmed = status.strip();
            Set<String> allowed = isMailKind(kind) ? MAIL_STATUSES : PLAYER_STATUSES;
            check(allowed.contains(trimmed), "筛选状态非法");
            where.append(" AND status=?");
            filterArgs.add(trimmed);
        }
        List<Object> pageArgs = new ArrayList<>(filterArgs);
        pageArgs.add(pageSize);
        pageArgs.add((long) (page - 1) * pageSize);
        ObjectNode result = mapper.createObjectNode();
        var records = result.putArray("records");
        jdbc.query("SELECT id,command_type,operator_name,approver_name,approved_at_ms,expires_at_ms,player_id,reason,request_json,status,result_json,created_ms,updated_ms FROM gm_command "
                + where + " ORDER BY created_ms DESC,id DESC LIMIT ? OFFSET ?", this::mapView, pageArgs.toArray()).forEach(records::add);
        // 总数只数到翻得到的最后一条，不为了一个页脚读完全部历史
        filterArgs.add((long) MAX_PAGE * pageSize);
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT 1 FROM gm_command " + where + " LIMIT ?) reachable", Long.class, filterArgs.toArray());
        result.put("total", total == null ? 0L : total);
        result.put("page", page);
        result.put("pageSize", pageSize);
        return result;
    }

    public ObjectNode auditHistory(String id, String kind) {
        check(id != null && id.matches("[1-9][0-9]{0,19}"), "命令 ID 非法");
        Row command = row(id, false);
        if (!kind.equals(command.view.path("commandType").asText())) {
            throw conflict("命令类型与操作入口不符");
        }
        ObjectNode result = mapper.createObjectNode().put("commandId", id);
        var records = result.putArray("records");
        jdbc.query("SELECT id,operator_name,event,attempt,result_json,created_ms FROM gm_command_audit WHERE command_id=? ORDER BY id ASC",
                (rs, index) -> {
                    ObjectNode entry = mapper.createObjectNode()
                            .put("id", Long.toString(rs.getLong("id")))
                            .put("operator", new String(rs.getBytes("operator_name"), StandardCharsets.UTF_8))
                            .put("event", rs.getString("event"))
                            .put("attempt", rs.getLong("attempt"))
                            .put("createdAt", Instant.ofEpochMilli(rs.getLong("created_ms")).toString());
                    String rawResult = rs.getString("result_json");
                    entry.set("result", rawResult == null ? mapper.nullNode() : parse(rawResult));
                    return entry;
                }, id).forEach(records::add);
        return result;
    }

    /**
     * 双人复核批准：第二个人批准 DRAFT 命令，Java 与 SQL UPDATE 条件各判一次「两人不同」，
     * 仅首次批准记录批准人与批准时刻，24 小时过期申请拒绝批准；提交后同步打审计日志。
     */
    public ObjectNode approve(String id, String approver) {
        check(id != null && id.matches("[1-9][0-9]{0,19}"), "命令 ID 非法");
        check(approver != null && !approver.isBlank() && bytes(approver).length <= 512, "批准人非法");
        ObjectNode view = tx.execute(status -> {
            Row current = row(id, true);
            String proposer = current.view.path("operator").asText();
            if (proposer.equals(approver)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "双人复核禁止自批：批准人必须与发起人不同");
            }
            if (!"DRAFT".equals(current.view.path("status").asText())) {
                throw conflict("仅 DRAFT 状态命令可批准");
            }
            long now = clock.millis();
            if (current.expiresAtMs > 0L && now > current.expiresAtMs) {
                throw conflict("申请已超过 24 小时有效期，请重新发起");
            }
            int changed = jdbc.update(
                    "UPDATE gm_command SET status='APPROVED',approver_name=?,approved_at_ms=?,updated_ms=? "
                            + "WHERE id=? AND status='DRAFT' AND operator_name<>? AND approver_name IS NULL",
                    bytes(approver), now, now, id, bytes(approver));
            if (changed != 1) {
                throw conflict("命令已被批准、自批冲突或状态已变更");
            }
            audit(id, approver, "APPROVED", current.attempt, null, now);
            return get(id);
        });
        auditLog.info("[GmDualControl] event=APPROVED command_id={} proposer={} approver={} approved_at_ms={}",
                id, view.path("operator").asText(), approver, view.path("approvedAtMs").asLong());
        return view;
    }

    /** 双人复核驳回 DRAFT 命令。 */
    public ObjectNode reject(String id, String reviewer, String rejectReason) {
        check(id != null && id.matches("[1-9][0-9]{0,19}"), "命令 ID 非法");
        check(reviewer != null && !reviewer.isBlank() && bytes(reviewer).length <= 512, "驳回人非法");
        check(rejectReason != null && !rejectReason.isBlank() && rejectReason.length() <= 500, "驳回原因不能为空");
        ObjectNode view = tx.execute(status -> {
            Row current = row(id, true);
            if (!"DRAFT".equals(current.view.path("status").asText())) {
                throw conflict("仅 DRAFT 状态命令可驳回");
            }
            long now = clock.millis();
            ObjectNode detail = mapper.createObjectNode().put("rejectedBy", reviewer).put("reason", rejectReason);
            int changed = jdbc.update(
                    "UPDATE gm_command SET status='REJECTED_APPROVAL',result_json=?,updated_ms=? WHERE id=? AND status='DRAFT'",
                    detail.toString(), now, id);
            if (changed != 1) {
                throw conflict("命令状态已变更，无法驳回");
            }
            audit(id, reviewer, "REJECTED_APPROVAL", current.attempt, detail, now);
            return get(id);
        });
        auditLog.info("[GmDualControl] event=REJECTED_APPROVAL command_id={} reviewer={} reason={}",
                id, reviewer, rejectReason);
        return view;
    }

    /** 发起人撤回自己的 DRAFT 命令。 */
    public ObjectNode withdraw(String id, String proposer) {
        check(id != null && id.matches("[1-9][0-9]{0,19}"), "命令 ID 非法");
        check(proposer != null && !proposer.isBlank(), "撤回人非法");
        ObjectNode view = tx.execute(status -> {
            Row current = row(id, true);
            if (!proposer.equals(current.view.path("operator").asText())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅发起人可撤回草稿");
            }
            if (!"DRAFT".equals(current.view.path("status").asText())) {
                throw conflict("仅 DRAFT 状态命令可撤回");
            }
            long now = clock.millis();
            int changed = jdbc.update(
                    "UPDATE gm_command SET status='WITHDRAWN',updated_ms=? WHERE id=? AND status='DRAFT' AND operator_name=?",
                    now, id, bytes(proposer));
            if (changed != 1) {
                throw conflict("命令状态已变更，无法撤回");
            }
            audit(id, proposer, "WITHDRAWN", current.attempt, null, now);
            return get(id);
        });
        auditLog.info("[GmDualControl] event=WITHDRAWN command_id={} proposer={}", id, proposer);
        return view;
    }

    public ObjectNode send(String id, String operator, Function<ObjectNode, ObjectNode> sender) {
        return sendInternal(id, operator, sender, "MAIL");
    }

    public ObjectNode sendSystemMail(String id, String operator, Function<ObjectNode, ObjectNode> sender) {
        return sendInternal(id, operator, sender, "SYSTEM_MAIL");
    }

    public ObjectNode sendMailCampaign(String id, String operator, Function<ObjectNode, ObjectNode> sender) {
        return sendInternal(id, operator, sender, "MAIL_CAMPAIGN");
    }

    public ObjectNode sendPlayerCommand(String id, String operator, Function<ObjectNode, ObjectNode> sender) {
        return sendInternal(id, operator, sender, "PLAYER");
    }

    public ObjectNode sendOps(String id, String operator, Function<ObjectNode, ObjectNode> sender) {
        return sendInternal(id, operator, sender, "OPS");
    }

    /** 发送内容里带的批准记录；开发环境免批准时没有。 */
    static Optional<AdminApproval> approvalOf(JsonNode request) {
        JsonNode approval = request.path("approval");
        return approval.isObject() ? Optional.of(AdminApproval.newBuilder()
                .setApprovalId(approval.path("approvalId").asText())
                .setProposer(approval.path("proposer").asText())
                .setApprover(approval.path("approver").asText())
                .setApprovedAtMs(approval.path("approvedAtMs").asLong())
                .build()) : Optional.empty();
    }

    private ObjectNode sendInternal(String id, String operator, Function<ObjectNode, ObjectNode> sender, String kind) {
        Objects.requireNonNull(sender, "sender");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Sending inside an ambient transaction is forbidden");
        }
        boolean mailKind = isMailKind(kind);
        String complete = mailKind ? "DELIVERED" : "EXECUTED";
        long leaseMs = kind.equals("MAIL_CAMPAIGN") ? CAMPAIGN_LEASE_MS : SENDING_LEASE_MS;
        Row claimed = tx.execute(status -> {
            Row current = row(id, true);
            if (!kind.equals(current.view.path("commandType").asText())) {
                throw conflict("命令类型与操作入口不符");
            }
            if (!current.view.path("operator").asText().equals(operator)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅草稿创建者可发送");
            }
            String st = current.view.path("status").asText();
            if (st.equals(complete)) {
                return current;
            }
            if (dualControlRequired) {
                if ("DRAFT".equals(st)) {
                    throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "高风险命令需第二名管理员批准后方可执行");
                }
                if (current.approver == null || current.approver.isEmpty() || current.approver.equals(operator)
                        || current.approvedAtMs <= 0L) {
                    throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "双人复核批准记录缺失或无效");
                }
            }
            long now = clock.millis();
            boolean initialReady = "DRAFT".equals(st) || "APPROVED".equals(st);
            // 已经发出过一次的命令（结果未知）不再看有效期，要能一直重试到有定论
            if (dualControlRequired && initialReady && current.expiresAtMs > 0L && now > current.expiresAtMs) {
                throw conflict("申请已超过 24 小时有效期，请重新发起");
            }
            if (mailKind && initialReady) {
                JsonNode mailNode = kind.equals("MAIL_CAMPAIGN") ? current.fullRequest.path("mail") : current.fullRequest;
                long expireMs = parsePositiveLong(mailNode.path("expireMs").asText(""));
                if (expireMs <= now) {
                    throw conflict("邮件草稿已过设定到期时间，请重新创建草稿");
                }
            }
            if (kind.equals("PLAYER") && initialReady) {
                long issuedAtMs = parsePositiveLong(current.fullRequest.path("issuedAtMs").asText(""));
                long age = now - issuedAtMs;
                if (issuedAtMs <= 0 || age < 0 || age > PLAYER_DRAFT_TTL_MS) {
                    throw conflict("草稿已过期，请重新创建并核对");
                }
            }
            int changed;
            String allowedInitial = dualControlRequired ? "'APPROVED'" : "'DRAFT','APPROVED'";
            if (mailKind || current.fullRequest.path("retryable").asBoolean(false)) {
                changed = jdbc.update("UPDATE gm_command SET status='SENDING',attempt=attempt+1,updated_ms=? "
                                + "WHERE id=? AND attempt=? AND (status IN (" + allowedInitial + ",'UNKNOWN') OR (status='SENDING' AND updated_ms<?))",
                        now, id, current.attempt, now - leaseMs);
            } else {
                changed = jdbc.update("UPDATE gm_command SET status='SENDING',attempt=attempt+1,updated_ms=? "
                        + "WHERE id=? AND attempt=? AND status IN (" + allowedInitial + ")", now, id, current.attempt);
            }
            if (changed != 1) {
                throw conflict("命令正在发送或已拒绝，请核对当前状态");
            }
            audit(id, operator, "SENDING", current.attempt + 1, null, now);
            return row(id, false);
        });
        if (claimed.view.path("status").asText().equals(complete)) {
            return claimed.view;
        }
        ObjectNode outcome;
        String state;
        ObjectNode payload = claimed.fullRequest.deepCopy();
        // 场景的玩家命令没有批准记录这一项；活动邮件的批准记录跟着建活动那一次请求走
        if (!kind.equals("PLAYER") && claimed.approver != null && !claimed.approver.isEmpty() && claimed.approvedAtMs > 0L) {
            ObjectNode approved = kind.equals("MAIL_CAMPAIGN") ? (ObjectNode) payload.get("mail") : payload;
            approved.putObject("approval")
                    .put("approvalId", id)
                    .put("proposer", operator)
                    .put("approver", claimed.approver)
                    .put("approvedAtMs", claimed.approvedAtMs);
        }
        try {
            outcome = Objects.requireNonNull(sender.apply(payload));
            state = complete;
        } catch (GmGamePort.CallFailure error) {
            // 重试被拒绝只说明这一次没执行：前一次的结果还是未知，不能改记成从没执行过
            boolean unknown = error.isOutcomeUnknown() || claimed.attempt > 1;
            outcome = mapper.createObjectNode().put("code", error.getCode()).put("message", error.getMessage())
                    .put("tipId", error.getTipId()).put("outcomeUnknown", unknown);
            state = unknown ? "UNKNOWN" : "REJECTED";
        } catch (RuntimeException error) {
            auditLog.error("[GmCommand] send failed unexpectedly, outcome unknown command_id={} kind={}", id, kind, error);
            outcome = mapper.createObjectNode().put("code", "UNEXPECTED_FAILURE").put("outcomeUnknown", true);
            state = "UNKNOWN";
        }
        final ObjectNode frozenOutcome = outcome.deepCopy();
        final String finalState = state;
        return tx.execute(status -> {
            long now = clock.millis();
            int changed = jdbc.update("UPDATE gm_command SET status=?,result_json=?,updated_ms=? "
                            + "WHERE id=? AND status='SENDING' AND attempt=?",
                    finalState, frozenOutcome.toString(), now, id, claimed.attempt);
            if (changed == 1) {
                audit(id, operator, finalState, claimed.attempt, frozenOutcome, now);
            }
            return get(id);
        });
    }

    private static int validDays(ObjectNode node) {
        check(node.path("validDays").isIntegralNumber() && node.path("validDays").canConvertToInt(), "有效天数非法");
        int days = node.path("validDays").asInt();
        check(days >= 1 && days <= 30, "有效天数须为 1 至 30");
        return days;
    }

    private static void rejectFrozenFields(ObjectNode node, boolean forbidRecipientPlayerId) {
        for (String field : FROZEN_MAIL_FIELDS) {
            check(!node.has(field), "不得覆盖服务端冻结字段");
        }
        if (forbidRecipientPlayerId) {
            check(!node.has("recipientPlayerId"), "不得覆盖服务端冻结字段");
        }
    }

    private static boolean isMailKind(String kind) {
        return kind.equals("MAIL") || kind.equals("SYSTEM_MAIL") || kind.equals("MAIL_CAMPAIGN");
    }

    private String nextId() {
        for (int i = 0; i < 8; i++) {
            long candidate = ids.getAsLong() & Long.MAX_VALUE;
            if (candidate != 0) {
                return Long.toString(candidate);
            }
        }
        throw new IllegalStateException("Command ID generation failed");
    }

    private static long parsePositiveLong(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) {
            return 0L;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException error) {
            return 0L;
        }
    }

    private ObjectNode replay(Row old, String player, String reason, ObjectNode original, String kind) {
        if (!old.view.path("commandType").asText().equals(kind)
                || !old.view.path("playerId").asText().equals(player)
                || !old.view.path("reason").asText().equals(reason)
                || !old.original.equals(original)) {
            throw conflict("同一幂等号不能更换玩家、原因或发放内容");
        }
        return old.view;
    }

    private List<Row> byKey(String operator, String key) {
        return jdbc.query("SELECT * FROM gm_command WHERE operator_name=? AND client_request_id=?",
                this::map, bytes(operator), bytes(key));
    }

    private Row row(String id, boolean lock) {
        List<Row> rows = jdbc.query("SELECT * FROM gm_command WHERE id=?" + (lock ? " FOR UPDATE" : ""), this::map, id);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "命令不存在");
        }
        return rows.get(0);
    }

    private ObjectNode mapView(ResultSet rs, int index) throws SQLException {
        String commandType = rs.getString("command_type");
        return buildView(rs, commandType, parse(rs.getString("request_json")));
    }

    private Row map(ResultSet rs, int index) throws SQLException {
        String commandType = rs.getString("command_type");
        ObjectNode fullRequest = parse(rs.getString("request_json"));
        byte[] approverBytes = rs.getBytes("approver_name");
        String approver = approverBytes == null ? "" : new String(approverBytes, StandardCharsets.UTF_8);
        return new Row(buildView(rs, commandType, fullRequest), fullRequest, parse(rs.getString("input_json")),
                rs.getLong("attempt"), approver, rs.getLong("approved_at_ms"), rs.getLong("expires_at_ms"));
    }

    private ObjectNode buildView(ResultSet rs, String commandType, ObjectNode fullRequest) throws SQLException {
        ObjectNode view = mapper.createObjectNode()
                .put("id", rs.getString("id"))
                .put("commandType", commandType)
                .put("status", rs.getString("status"))
                .put("operator", new String(rs.getBytes("operator_name"), StandardCharsets.UTF_8))
                .put("playerId", rs.getString("player_id"))
                .put("reason", rs.getString("reason"))
                .put("createdAt", Instant.ofEpochMilli(rs.getLong("created_ms")).toString())
                .put("updatedAt", Instant.ofEpochMilli(rs.getLong("updated_ms")).toString());
        byte[] approverBytes = rs.getBytes("approver_name");
        if (approverBytes != null && approverBytes.length > 0) {
            view.put("approver", new String(approverBytes, StandardCharsets.UTF_8));
            view.put("approvedAtMs", rs.getLong("approved_at_ms"));
        }
        long expiresAt = rs.getLong("expires_at_ms");
        if (expiresAt > 0L) {
            view.put("expiresAtMs", expiresAt);
        }
        view.set("request", commandType.equals("MAIL_CAMPAIGN") ? compactCampaignRequest(fullRequest) : fullRequest.deepCopy());
        if (commandType.equals("PLAYER")) {
            view.put("operation", fullRequest.path("operation").asText());
        } else if (commandType.equals("OPS")) {
            view.put("target", fullRequest.path("target").asText()).put("command", fullRequest.path("command").asText());
        }
        String result = rs.getString("result_json");
        view.set("result", result == null ? mapper.nullNode() : parse(result));
        return view;
    }

    private ObjectNode compactCampaignRequest(ObjectNode fullRequest) {
        ObjectNode compact = mapper.createObjectNode();
        JsonNode mail = fullRequest.get("mail");
        if (mail != null) {
            compact.set("mail", mail.deepCopy());
        }
        ArrayNode sample = compact.putArray("recipientSample");
        long total = 0;
        int shardCount = 0;
        JsonNode shards = fullRequest.get("shards");
        if (shards != null && shards.isArray()) {
            shardCount = shards.size();
            for (JsonNode shard : shards) {
                if (!shard.isArray()) {
                    continue;
                }
                total += shard.size();
                for (JsonNode id : shard) {
                    if (sample.size() < CAMPAIGN_SAMPLE_LIMIT) {
                        sample.add(id.asText());
                    } else {
                        break;
                    }
                }
            }
        }
        compact.put("totalRecipients", total);
        compact.put("shardCount", shardCount);
        return compact;
    }

    private ObjectNode parse(String json) {
        try {
            return (ObjectNode) mapper.readTree(json);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Persisted command JSON is invalid", error);
        }
    }

    private void audit(String id, String operator, String event, long attempt, ObjectNode result, long now) {
        jdbc.update("INSERT INTO gm_command_audit (command_id,operator_name,event,attempt,result_json,created_ms) VALUES (?,?,?,?,?,?)",
                id, bytes(operator), event, attempt, result == null ? null : result.toString(), now);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void check(boolean allowed, String message) {
        if (!allowed) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
        }
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private record Row(ObjectNode view, ObjectNode fullRequest, ObjectNode original, long attempt,
                       String approver, long approvedAtMs, long expiresAtMs) {
    }
}
