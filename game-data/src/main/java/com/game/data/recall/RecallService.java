package com.game.data.recall;

import com.game.data.DataProperties;
import com.game.data.ops.OpsException;
import com.game.data.ops.OpsJobService;
import com.game.data.ops.OpsRequests;
import com.game.data.ops.pb.OpsJobKind;
import com.game.data.recall.RecallPlanner.Filter;
import com.game.data.recall.RecallPlanner.Plan;
import com.game.table.ConfigTables;
import com.game.table.ItemTable;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;

/**
 * 批量回收的受理（data-ops-spec §5；对应 108 BatchRecallItems）。预览同步返回计划与 {@code planDigest}；
 * 执行要写开关、幂等键、原因和预览给的摘要，流水全部落库之后按同样的条件重新匹配，摘要一致才冻结计划交给作业框架。
 * 作业与回档共用一个单飞槽，两者不会同时跑。
 */
public final class RecallService {

    public static final String PATH = "/admin/recalls";
    /** 空计划的业务错误码（同 C++/Go：不当成功）。 */
    static final int EMPTY_PLAN_ERROR_CODE = 37;

    /** 请求体（§5.2）。执行必须带双人复核批准记录。 */
    public record Body(List<String> players, String kind, Long currencyType, Long itemConfigId, Long sinceMs, Long untilMs,
                       List<Integer> reasons, String ifOnline, String shortfall, String reason, Boolean dryRun,
                       String planDigest, OpsRequests.Approval approval) {

        /** 只预览。{@code dryRun} 缺省 true：缺了开关绝不当执行。 */
        public boolean preview() {
            return dryRun == null || dryRun;
        }
    }

    private final RecallPlanner planner;
    private final IngestCompleteness ingest;
    private final ConfigTables tables;
    private final RecallJob.Deps deps;
    private final OpsJobService jobs;
    private final DataProperties props;
    private final Clock clock;

    public RecallService(RecallPlanner planner, IngestCompleteness ingest, ConfigTables tables, RecallJob.Deps deps,
                         OpsJobService jobs, DataProperties props, Clock clock) {
        this.planner = planner;
        this.ingest = ingest;
        this.tables = tables;
        this.deps = deps;
        this.jobs = jobs;
        this.props = props;
        this.clock = clock;
        deps.metrics().registerOpsPlayers(RecallJob.KIND, RecallJob.PLAYER_OUTCOMES);
    }

    /** 预览返回带 {@code dryRun=true} 的计划；执行返回受理应答体（{@code jobId}）。 */
    public Map<String, Object> handle(Body body, String operator, String idempotencyKey) {
        if (body == null) {
            throw OpsException.badRequest("缺少请求体");
        }
        boolean kick = choose("ifOnline", body.ifOnline(), "reject", "kick");
        boolean attachDebt = choose("shortfall", body.shortfall(), "report", "debt");
        List<Long> players = body.players() == null ? List.of()
                : body.players().stream().map(p -> OpsRequests.u64("players", p)).toList();
        Filter filter = RecallPlanner.filter(players, body.kind(), body.currencyType(), body.itemConfigId(), body.sinceMs(),
                body.untilMs(), body.reasons(), clock.millis(), props.retention().transactionLog(), props.ops().maxWindow());
        if (attachDebt && !filter.currency()) {
            throw OpsException.badRequest("shortfall=debt applies to currency only");
        }
        boolean stackable = !filter.currency() && stackable(filter.itemConfigId());

        if (body.preview()) {
            Map<String, Object> out = planner.preview(planner.match(filter, operator, OpsRequests.text("reason", body.reason())),
                    stackable);
            IngestCompleteness.Verdict verdict = ingest.check(filter.untilMs());
            out.put("ingestComplete", verdict.complete());
            out.put("ingestReason", verdict.reason());
            out.put("ingestDetail", verdict.detail());
            return out;
        }
        if (!props.ops().enabled()) {
            throw new OpsException(HttpStatus.SERVICE_UNAVAILABLE, OpsException.OPS_DISABLED,
                    "ops writes are disabled (game.data.ops.enabled=false); dry-run stays available");
        }
        String reason = OpsRequests.reason(body.reason());
        String key = OpsRequests.idempotencyKey(idempotencyKey);
        if (body.planDigest() == null || body.planDigest().isBlank()) {
            throw OpsException.badRequest("planDigest is required: run dryRun first");
        }
        String canonical = filter.canonical() + "\nkick=" + kick + "\ndebt=" + attachDebt + "\nplanDigest=" + body.planDigest();
        Optional<Map<String, Object>> replay = jobs.replay(OpsJobKind.OPS_JOB_RECALL, key,
                OpsRequests.requestHash("POST", PATH, canonical));
        if (replay.isPresent()) {
            return replay.get();
        }
        // 先等流水落齐再匹配：反过来的话，匹配之后才入库的那几行不在计划里，也不会有人知道
        IngestCompleteness.Verdict verdict = ingest.check(filter.untilMs());
        if (!verdict.complete()) {
            throw new OpsException(HttpStatus.CONFLICT, OpsException.INGEST_LAGGING,
                    "transaction flows up to untilMs are not all ingested yet, retry later",
                    Map.of("ingestReason", verdict.reason(), "ingestDetail", verdict.detail()), null);
        }
        Plan plan = planner.match(filter, operator, reason);
        if (!plan.digest().equals(body.planDigest())) {
            throw new OpsException(HttpStatus.CONFLICT, OpsException.PLAN_DIGEST_MISMATCH,
                    "the plan changed since the preview, run dryRun again", Map.of("planDigest", plan.digest()), null);
        }
        int planned = plan.dues().size();
        if (planned == 0) {
            throw new OpsException(HttpStatus.UNPROCESSABLE_ENTITY, OpsException.EMPTY_RECALL_PLAN, "nothing to recall",
                    Map.of("errorCode", EMPTY_PLAN_ERROR_CODE, "needsReview", plan.needsReview().size()), null);
        }
        int max = props.ops().maxPlayersPerJob();
        if (planned > max) {
            throw new OpsException(HttpStatus.UNPROCESSABLE_ENTITY, OpsException.PLAN_TOO_LARGE,
                    "too many players for one job, narrow the window", Map.of("players", planned, "max", max), null);
        }
        Map<String, Object> request = new LinkedHashMap<>(filter.view());
        request.put("players", filter.players().stream().map(Long::toUnsignedString).toList());
        request.put("ifOnline", kick ? "kick" : "reject");
        request.put("shortfall", attachDebt ? "debt" : "report");
        request.put("planDigest", plan.digest());
        request.put("approval", body.approval());
        return jobs.submit(new OpsJobService.Submission(OpsJobKind.OPS_JOB_RECALL, PATH, canonical, request, operator, reason, key,
                planned, new RecallJob(deps, plan, kick, stackable, attachDebt)));
    }

    /** 能不能叠加决定按数量收还是按实例收；配表里没有的物品收不了。 */
    private boolean stackable(int itemConfigId) {
        ItemTable item = tables.item().find(itemConfigId).orElseThrow(() -> OpsException.badRequest(
                "itemConfigId is not in the item table: " + Integer.toUnsignedString(itemConfigId)));
        return item.getMaxStackSize() > 1;
    }

    /** 二选一的参数：没给或给了 {@code normal} 为 false，给了 {@code other} 为 true。 */
    private static boolean choose(String name, String value, String normal, String other) {
        if (value == null || value.equals(normal)) {
            return false;
        }
        if (value.equals(other)) {
            return true;
        }
        throw OpsException.badRequest(name + " 只能是 " + normal + " / " + other);
    }
}
