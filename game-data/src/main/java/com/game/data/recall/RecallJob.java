package com.game.data.recall;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.data.metrics.DataMetrics;
import com.game.data.ops.JobContext;
import com.game.data.ops.OpsException;
import com.game.data.ops.OpsJobRunner.JobAbortedException;
import com.game.data.ops.OpsJobRunner.JobBody;
import com.game.data.ops.OpsJobRunner.JobResult;
import com.game.data.ops.OpsJobStore;
import com.game.data.ops.fence.AdminOwnership;
import com.game.data.ops.fence.AdminOwnership.Claim;
import com.game.data.ops.pb.OpsJobEventType;
import com.game.data.ops.pb.OpsJobPlayerRow;
import com.game.data.ops.pb.OpsJobStatus;
import com.game.data.recall.RecallPlanner.Plan;
import com.game.data.recall.RecallPlanner.PlayerDue;
import com.game.data.rollback.BattleLockGate;
import java.math.BigInteger;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 按冻结的计划逐人回收（data-ops-spec §5.5）。每批 {@value #BATCH} 人：夺归属（在线的按 {@code ifOnline} 报告或请下线）→ 查战斗锁 →
 * 逐人一个写事务 → 释放。夺不到、在战斗、存档读不懂的玩家记下原因，其余照常；他们的源流水没用掉，下次再收。
 *
 * <p>取消、超时与停服在两名玩家之间生效，已经收完的不撤销。最终统计从作业明细读：提交确认丢失的写以库里的结局为准。
 */
public final class RecallJob implements JobBody {

    private static final Logger log = LoggerFactory.getLogger(RecallJob.class);
    private static final Logger audit = LoggerFactory.getLogger("game.audit.ops");

    static final String KIND = "recall";
    /** 一批同时占住归属的人数：离线玩家在这一批做完之前登不进来。 */
    static final int BATCH = 50;
    /** 连续这么多人写失败就停：多半是库出了故障。 */
    static final int MAX_CONSECUTIVE_FAILURES = 3;
    private static final Duration CANCEL_POLL = Duration.ofSeconds(1);
    private static final int PAGE = 500;

    static final String PLAYER_NOT_FOUND = "player_not_found";
    static final String PLAYER_ONLINE = "player_online";
    static final String PLAYER_BUSY = "player_busy";
    static final String FAILED = "failed";
    static final String NOT_EXECUTED = "not_executed";
    static final String CANCELLED = "cancelled";
    private static final String JOB_TIMEOUT = "job_timeout";
    /** 有玩家没处理，或处理了但没收够（对应 C++/Go 的错误码 36）。 */
    static final String INCOMPLETE = "recall_incomplete";

    /** 指标 {@code game_data_ops_players_total{kind="recall"}} 的结局集合，装配时全部预建为 0；加新结局要加进来。 */
    static final List<String> PLAYER_OUTCOMES = List.of(metric(RecallWriter.RECALLED), metric(RecallWriter.SHORTFALL),
            PLAYER_NOT_FOUND, PLAYER_ONLINE, PLAYER_BUSY, RecallDeduction.IN_BATTLE, "battle_lock_unknown",
            RecallWriter.STATE_INVALID, RecallDeduction.VERSION_SKEW, RecallWriter.FENCE_LOST, RecallWriter.PLAN_CHANGED,
            RecallWriter.ID_UNAVAILABLE, FAILED, NOT_EXECUTED, CANCELLED);

    /** 装配一次、各次回收共用的依赖。 */
    public record Deps(RecallWriter writer, AdminOwnership ownership, BattleLockGate battleLocks, OpsJobStore jobs,
                       DataMetrics metrics, ObjectMapper json, Duration claimWait) {
    }

    private final Deps d;
    private final Plan plan;
    private final boolean kick;
    private final boolean stackable;
    private final boolean attachDebt;

    /** 提前停下的原因，也是那时的作业结果码；null = 没停。 */
    private String stopped;
    private int consecutiveFailures;
    private long nextCancelPollNanos = System.nanoTime();

    RecallJob(Deps deps, Plan plan, boolean kick, boolean stackable, boolean attachDebt) {
        this.d = deps;
        this.plan = plan;
        this.kick = kick;
        this.stackable = stackable;
        this.attachDebt = attachDebt;
    }

    @Override
    public JobResult run(JobContext ctx) {
        for (PlayerDue due : plan.dues()) {
            ctx.checkpoint();
            d.jobs().insertPlayer(OpsJobPlayerRow.newBuilder().setJobId(ctx.jobId()).setPlayerId(due.playerId())
                    .setOutcome(OpsJobStore.PLANNED).setDetailJson(toJson(detail(due))).build());
        }
        ctx.eventQuietly(OpsJobEventType.OPS_JOB_EVENT_PLANNED, Map.of("players", plan.dues().size(), "planDigest", plan.digest()));

        RecallWriter.Order order = new RecallWriter.Order(ctx.jobId(), ctx.operator(), plan.filter(), stackable, attachDebt);
        for (int from = 0; from < plan.dues().size() && !halted(ctx); from += BATCH) {
            batch(ctx, order, plan.dues().subList(from, Math.min(from + BATCH, plan.dues().size())));
        }
        return conclude(ctx);
    }

    /** RESULT 之后把还占着的归属全部放掉；正常情况下每批做完就放了，这里兜住中途抛异常的。 */
    @Override
    public void afterResult(JobContext ctx) {
        d.ownership().releaseAll();
    }

    private void batch(JobContext ctx, RecallWriter.Order order, List<PlayerDue> batch) {
        Map<Long, Long> epochs = claim(ctx, batch);
        if (epochs.isEmpty()) {
            return;
        }
        BattleLockGate.Result locks = d.battleLocks().check(List.copyOf(epochs.keySet()), ctx::checkpoint);
        for (PlayerDue due : batch) {
            Long epoch = epochs.get(due.playerId());
            if (epoch == null) {
                continue;
            }
            String blocked = locks.outcome(due.playerId());
            if (blocked != null) {
                finish(ctx, due, blocked);
            } else if (halted(ctx)) {
                break;
            } else {
                recall(ctx, order, due, epoch);
            }
        }
        d.ownership().releaseMany(epochs.keySet());
    }

    /**
     * 夺这一批的归属，返回夺到的玩家与 epoch。离线的直接夺到；{@code kick} 时先把在线的一起请下线，再共用一个截止时刻逐个等，
     * 一批最多等一个 claim-wait。
     */
    private Map<Long, Long> claim(JobContext ctx, List<PlayerDue> batch) {
        Map<Long, Long> epochs = new LinkedHashMap<>();
        Map<PlayerDue, Long> online = new LinkedHashMap<>();
        for (PlayerDue due : batch) {
            if (halted(ctx)) {
                return epochs;
            }
            Claim claim = d.ownership().claim(due.playerId(), false, d.claimWait(), ctx::pause);
            if (kick && claim instanceof Claim.Online o) {
                online.put(due, o.heldEpoch());
            } else {
                settle(ctx, due, claim, epochs);
            }
        }
        online.forEach((due, heldEpoch) -> d.ownership().requestTakeover(due.playerId(), heldEpoch));
        long deadline = System.nanoTime() + d.claimWait().toNanos();
        for (Map.Entry<PlayerDue, Long> e : online.entrySet()) {
            if (halted(ctx)) {
                return epochs;
            }
            long left = deadline - System.nanoTime();
            settle(ctx, e.getKey(), left <= 0 ? new Claim.Busy(e.getValue())
                    : d.ownership().claim(e.getKey().playerId(), true, Duration.ofNanos(left), ctx::pause), epochs);
        }
        return epochs;
    }

    private void settle(JobContext ctx, PlayerDue due, Claim claim, Map<Long, Long> epochs) {
        switch (claim) {
            case Claim.Claimed c -> epochs.put(due.playerId(), c.epoch());
            case Claim.Online o -> finish(ctx, due, PLAYER_ONLINE);
            case Claim.Busy b -> finish(ctx, due, PLAYER_BUSY);
            case Claim.NotFound n -> finish(ctx, due, PLAYER_NOT_FOUND);
            case Claim.Failed f -> {
                finish(ctx, due, FAILED);
                countFailure();
            }
        }
    }

    private void recall(JobContext ctx, RecallWriter.Order order, PlayerDue due, long epoch) {
        if (d.ownership().epochOf(due.playerId()).isEmpty()) {
            finish(ctx, due, RecallWriter.FENCE_LOST);
            return;
        }
        String outcome;
        try {
            outcome = d.writer().write(order, due, epoch);
        } catch (RuntimeException e) {
            log.error("recall write not confirmed job={} player={}", ctx.jobIdText(), Long.toUnsignedString(due.playerId()), e);
            countFailure();
            // 提交确认丢失时事务可能已经生效：明细随它一起改成了终态，下面这次条件更新就改不到，最终统计照库里的算
            finish(ctx, due, FAILED);
            return;
        }
        if (written(outcome)) {
            consecutiveFailures = 0;
            audit.info("recall applied job={} operator={} player={} owed={} outcome={}", ctx.jobIdText(), ctx.operator(),
                    Long.toUnsignedString(due.playerId()), due.amount(), outcome);
            return;
        }
        finish(ctx, due, outcome);
        if (RecallWriter.ID_UNAVAILABLE.equals(outcome)) {
            stopped = outcome;
        }
    }

    private void countFailure() {
        if (++consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            stopped = OpsException.SNAPSHOT_DB_ERROR;
        }
    }

    /** 该不该停：已经停下、超时、被取消。心跳丢失或线程被中断时抛出，之后不再写任何玩家。 */
    private boolean halted(JobContext ctx) {
        ctx.checkpoint();
        if (Thread.currentThread().isInterrupted()) {
            throw new JobAbortedException("recall interrupted between players");
        }
        if (stopped == null && ctx.timedOut()) {
            stopped = JOB_TIMEOUT;
        }
        if (stopped == null && System.nanoTime() - nextCancelPollNanos >= 0) {
            nextCancelPollNanos = System.nanoTime() + CANCEL_POLL.toNanos();
            stopped = ctx.cancelRequested() ? CANCELLED : null;
        }
        return stopped != null;
    }

    private void finish(JobContext ctx, PlayerDue due, String outcome) {
        d.jobs().finishPlayer(ctx.jobId(), due.playerId(), outcome, 0, 0, toJson(detail(due)), ctx.nowMs());
    }

    /** 收尾：没轮到的玩家记成没执行 / 已取消，按库里的明细汇总并定作业结局。 */
    private JobResult conclude(JobContext ctx) {
        d.jobs().finishRemainingPlayers(ctx.jobId(), CANCELLED.equals(stopped) ? CANCELLED : NOT_EXECUTED, ctx.nowMs());
        Map<String, Integer> outcomes = new TreeMap<>();
        BigInteger owed = BigInteger.ZERO;
        BigInteger taken = BigInteger.ZERO;
        BigInteger debt = BigInteger.ZERO;
        BigInteger shortfall = BigInteger.ZERO;
        int processed = 0;
        String firstFailure = null;
        long after = 0;
        List<OpsJobPlayerRow> page;
        do {
            page = d.jobs().players(ctx.jobId(), after, PAGE);
            for (OpsJobPlayerRow row : page) {
                after = row.getPlayerId();
                outcomes.merge(row.getOutcome(), 1, Integer::sum);
                d.metrics().opsPlayer(KIND, metric(row.getOutcome()));
                JsonNode detail = parse(row.getDetailJson());
                owed = owed.add(amount(detail, "owed"));
                taken = taken.add(amount(detail, "taken"));
                debt = debt.add(amount(detail, "debt"));
                shortfall = shortfall.add(amount(detail, "shortfall"));
                if (written(row.getOutcome())) {
                    processed++;
                } else if (firstFailure == null) {
                    firstFailure = row.getOutcome();
                }
            }
        } while (page.size() == PAGE);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("planDigest", plan.digest());
        summary.put("outcomes", outcomes);
        summary.put("owed", owed.toString());
        summary.put("taken", taken.toString());
        summary.put("debt", debt.toString());
        summary.put("shortfall", shortfall.toString());
        summary.put("notProcessed", owed.subtract(taken).subtract(debt).subtract(shortfall).toString());
        if (stopped != null) {
            summary.put("stopped", stopped);
        }

        int planned = plan.dues().size();
        OpsJobStatus status;
        String code;
        if (processed == planned && shortfall.signum() == 0) {
            status = OpsJobStatus.OPS_JOB_SUCCEEDED;
            code = "ok";
        } else if (processed > 0) {
            status = OpsJobStatus.OPS_JOB_PARTIAL;
            code = stopped != null ? stopped : INCOMPLETE;
        } else if (CANCELLED.equals(stopped)) {
            status = OpsJobStatus.OPS_JOB_CANCELLED;
            code = CANCELLED;
        } else if (stopped != null || outcomes.containsKey(FAILED)) {
            status = OpsJobStatus.OPS_JOB_FAILED;
            code = stopped != null ? stopped : OpsException.SNAPSHOT_DB_ERROR;
        } else {
            status = OpsJobStatus.OPS_JOB_REJECTED;
            code = firstFailure;
        }
        return new JobResult(status, code, planned, processed, planned - processed, 0, 0, false, false, summary);
    }

    private static boolean written(String outcome) {
        return RecallWriter.RECALLED.equals(outcome) || RecallWriter.SHORTFALL.equals(outcome);
    }

    private static String metric(String outcome) {
        return outcome.toLowerCase(Locale.ROOT);
    }

    /** 明细里每种结局都有的部分。 */
    static Map<String, Object> detail(PlayerDue due) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("owed", due.amount());
        detail.put("sources", due.sources().size());
        return detail;
    }

    private static BigInteger amount(JsonNode detail, String name) {
        return detail.path(name).bigIntegerValue();
    }

    private JsonNode parse(String detail) {
        try {
            return d.json().readTree(detail);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("recall player detail is not valid JSON", e);
        }
    }

    private String toJson(Map<String, Object> value) {
        try {
            return d.json().writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialize recall detail", e);
        }
    }
}
