package com.game.team.metrics;

import com.game.table.MatchErrorTip;
import com.game.team.rules.TeamTips;
import com.game.team.service.TeamMethods;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * game-team 的低基数指标（Micrometer，经 actuator 以 Prometheus 格式导出；team-spec §7.2）。指标名与标签只在这里定义。
 *
 * <p>对应基线 go/match/internal/metrics/metrics.go:158-211：
 * <ul>
 *   <li>{@code game_team_requests_seconds{method, result}} ← {@code team_rpc_total{method, outcome}}（Java 改成 Timer，结果分类照 friend）；</li>
 *   <li>{@code game_team_commit_retries_total{op}} ← {@code team_commit_retry_total}；</li>
 *   <li>{@code game_team_pushes_total{kind, outcome}} ← {@code team_push_total}；</li>
 *   <li>{@code game_team_scene_refreshes_total{outcome}} ← {@code team_scene_refresh_total}（基线的 {@code no_node / empty_uuid} 在 Java 归进 error：
 *       找到节点就一定有实例号）；</li>
 *   <li>{@code game_team_matches_total{outcome}} ← {@code team_match_total}（多出 {@code success / gather_failed}：基线只计拒绝与退出排队）；</li>
 *   <li>{@code game_team_cross_zone_allowed} ← {@code team_cross_zone_allowed}（启动即上报本实例生效的开关）；</li>
 *   <li>{@code game_team_maintenance_failures_total{task}} ← {@code match_retention_purge_failures_total} 的组队部分，另含闲置解散。</li>
 * </ul>
 *
 * <p>全部可能出现的标签组合启动时预建为 0（基线不预建；不预建的话「从未发生」的序列不存在，{@code rate(...) > 0} 的告警既不报警也不报错）。
 * <b>标签基数</b>（AGENTS.md §5）：不以 player_id / team_id 作标签；{@code method} 只取 {@link TeamMethods} 的方法名或 {@link #UNROUTED}。
 * 线程安全。
 */
public final class TeamMetrics {

    static final String REQUESTS = "game.team.requests";
    static final String COMMIT_RETRIES = "game.team.commit.retries";
    static final String PUSHES = "game.team.pushes";
    static final String SCENE_REFRESHES = "game.team.scene.refreshes";
    static final String MATCHES = "game.team.matches";
    static final String CROSS_ZONE_ALLOWED = "game.team.cross.zone.allowed";
    static final String MAINTENANCE_FAILURES = "game.team.maintenance.failures";

    /** 不认识的消息号（不归 team 或契约里没有）。 */
    public static final String UNROUTED = "unrouted";

    /** 与 gate / login / friend 同一套 SLO 桶（5ms～10s）。 */
    static final Duration[] LATENCY_BUCKETS = {
            Duration.ofMillis(5), Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50),
            Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500), Duration.ofSeconds(1),
            Duration.ofMillis(2500), Duration.ofSeconds(5), Duration.ofSeconds(10)};

    /** 一个客户端请求的结果（{@code game.team.requests{result}}，team-spec §6.3 / §7.2）。 */
    public enum RequestResult {
        /** 应答体没有 error_message（成功）。 */
        OK,
        /** 应答体是非 4030 的 tip（业务拒绝，含 4029）。 */
        BUSINESS_ERROR,
        /** 应答体是 4030（team 段唯一的故障码）：依赖故障或处理器异常。 */
        INTERNAL_ERROR,
        /** 工作队列满或请求在队列里等过了预算（in-band 4030，D12）。 */
        OVERLOADED,
        /** 请求体解析失败（信封 1003）。 */
        BAD_REQUEST,
        /** 会话没有绑定玩家（player_id = 0）：in-band 4001、不带视图（基线 outcome=no_session）。 */
        UNAUTHENTICATED,
        /** 客户端上行了服务端推送的消息号 203 / 213 / 215（空操作，D13；基线不计）。 */
        FORBIDDEN,
        /** 不认识的消息号。 */
        UNSUPPORTED
    }

    /** 后台清扫的几件事；失败只记数，下一轮从头再试。 */
    public enum MaintenanceTask { IDLE_DISBAND, ACTION_PURGE, LAUNCH_PURGE }

    /** 推送种类（基线 notify.go）。 */
    public enum PushKind {
        /** 213 NotifyTeamSnapshot。 */
        SNAPSHOT,
        /** 215 NotifyTeamInvite。 */
        INVITE,
        /** 203 NotifyTeamEvent。 */
        EVENT
    }

    /** 推送结局（基线 notify.go；PlayerPushes 的映射见 team-spec §6.8）。 */
    public enum PushOutcome {
        /** SENT：已发布到在订阅的 gate。 */
        OK,
        /** OFFLINE：玩家不在线，没推（不算错误）。 */
        OFFLINE,
        /** GATE_UNREACHABLE / 异常 / 超出批预算 / 执行器拒绝。 */
        ERROR
    }

    /** 提交之后通知场景重读队伍的结局（基线 notify.go sceneOutcome*）。 */
    public enum SceneRefreshOutcome {
        OK,
        /** 玩家不在任何场景里，不用通知。 */
        NO_LOCATION,
        /** 定位或调用失败、目标实例不接受、超出预算、执行器已满。 */
        ERROR
    }

    /**
     * 整队开战的结局（基线 service.go、team-spec §5.2；match-spec §11 末行）。同步拒绝计前三个之一；已受理的在清开战锁那次提交时
     * 按匹配落库的终局计后三个之一，一局恰好一次（谁清的都一样：gather 回调、同号重试或后台恢复）。建票没得到确认的不计。
     */
    public enum MatchOutcome {
        /** 同步拒绝：业务码（4013 / 4018 / 4023–4029 等，以及论剑结算中 16034）。 */
        REJECTED,
        /** 同步拒绝：故障码 4030（含 game-match 调不通、应答缺字段、建票结果不明）。 */
        INTERNAL,
        /** 同步拒绝：不认识的码（码表漂移）。 */
        UNKNOWN_CODE,
        /** 开局成功（匹配落库的终局是 4）。 */
        SUCCESS,
        /** 没开成（匹配落库的终局是 5）。 */
        GATHER_FAILED,
        /** 整队没打成就退出了排队：主动取消，或有成员掉线、备战失败（基线 queue_canceled）。 */
        QUEUE_CANCELED
    }

    private final MeterRegistry registry;
    private final ConcurrentHashMap<String, Timer> requests = new ConcurrentHashMap<>();
    private final Map<String, Counter> commitRetries = new HashMap<>();
    private final Map<PushKind, Map<PushOutcome, Counter>> pushes = new EnumMap<>(PushKind.class);
    private final Map<SceneRefreshOutcome, Counter> sceneRefreshes = new EnumMap<>(SceneRefreshOutcome.class);
    private final Map<MatchOutcome, Counter> matches = new EnumMap<>(MatchOutcome.class);
    private final Map<MaintenanceTask, Counter> maintenanceFailures = new EnumMap<>(MaintenanceTask.class);
    private final AtomicInteger crossZoneAllowed = new AtomicInteger();

    /**
     * @param allowCrossZone 本实例生效的 {@code game.team.allow-cross-zone}（{@code game_team_cross_zone_allowed} 的值：1 允许 / 0 禁止）
     */
    public TeamMetrics(MeterRegistry registry, boolean allowCrossZone) {
        this.registry = registry;
        for (String method : TeamMethods.REQUESTS) {
            for (RequestResult result : List.of(RequestResult.OK, RequestResult.BUSINESS_ERROR, RequestResult.INTERNAL_ERROR,
                    RequestResult.OVERLOADED, RequestResult.BAD_REQUEST, RequestResult.UNAUTHENTICATED)) {
                timer(method, result);
            }
        }
        for (String method : TeamMethods.PUSHES) {
            timer(method, RequestResult.FORBIDDEN);
            timer(method, RequestResult.BAD_REQUEST);
        }
        timer(UNROUTED, RequestResult.UNSUPPORTED);
        for (String op : TeamMethods.REQUESTS) {
            commitRetries.put(op, Counter.builder(COMMIT_RETRIES)
                    .description("Team commits retried because the team changed between the read and the lock; a steady rise means many writers on one team")
                    .tag("op", op).register(registry));
        }
        for (PushKind kind : PushKind.values()) {
            Map<PushOutcome, Counter> byOutcome = new EnumMap<>(PushOutcome.class);
            for (PushOutcome outcome : PushOutcome.values()) {
                byOutcome.put(outcome, Counter.builder(PUSHES)
                        .description("Outcome of team pushes to clients: ok = handed to a subscribed gate, offline = player not online, "
                                + "error = dependency failure, no subscribed gate, or past the batch budget")
                        .tag("kind", tagValue(kind)).tag("outcome", tagValue(outcome)).register(registry));
            }
            pushes.put(kind, byOutcome);
        }
        for (SceneRefreshOutcome outcome : SceneRefreshOutcome.values()) {
            sceneRefreshes.put(outcome, Counter.builder(SCENE_REFRESHES)
                    .description("Outcome of telling a player's scene to reload the team after a commit: ok = accepted by the scene, "
                            + "no_location = the player is in no scene, error = lookup or call failed, refused, or past the budget")
                    .tag("outcome", tagValue(outcome)).register(registry));
        }
        for (MatchOutcome outcome : MatchOutcome.values()) {
            matches.put(outcome, Counter.builder(MATCHES)
                    .description("Outcome of StartTeamMatch: rejected / internal / unknown_code = refused in the reply, success / gather_failed = "
                            + "final result stored by game-match, queue_canceled = the party left the queue without a battle")
                    .tag("outcome", tagValue(outcome)).register(registry));
        }
        for (MaintenanceTask task : MaintenanceTask.values()) {
            maintenanceFailures.put(task, Counter.builder(MAINTENANCE_FAILURES)
                    .description("Team maintenance steps that failed and will be retried next round; a steady rise means that task is stuck")
                    .tag("task", tagValue(task)).register(registry));
        }
        crossZoneAllowed.set(allowCrossZone ? 1 : 0);
        Gauge.builder(CROSS_ZONE_ALLOWED, crossZoneAllowed, AtomicInteger::get)
                .description("game.team.allow-cross-zone in effect on this instance (1 allowed, 0 denied); instances that differ are a half-finished switch")
                .register(registry);
    }

    public Timer.Sample startTimer() {
        return Timer.start(registry);
    }

    public void requestCompleted(Timer.Sample sample, String method, RequestResult result) {
        sample.stop(timer(method, result));
    }

    /** 一次版本冲突（op = RPC 名；未登记的名字不计，防止 label 失控）。 */
    public void commitRetry(String op) {
        Counter counter = commitRetries.get(op);
        if (counter != null) {
            counter.increment();
        }
    }

    public void push(PushKind kind, PushOutcome outcome) {
        pushes.get(kind).get(outcome).increment();
    }

    public void sceneRefresh(SceneRefreshOutcome outcome) {
        sceneRefreshes.get(outcome).increment();
    }

    public void match(MatchOutcome outcome) {
        matches.get(outcome).increment();
    }

    public void maintenanceFailed(MaintenanceTask task) {
        maintenanceFailures.get(task).increment();
    }

    /**
     * 同步拒绝的定性（基线 rpcOutcome：按 tip 码表定性）：故障 → internal；其余的 team 段与匹配段的码 → rejected；都不是 → unknown_code。
     */
    public static MatchOutcome rejectOutcome(int code) {
        if (TeamTips.isFault(code)) {
            return MatchOutcome.INTERNAL;
        }
        return TeamTips.isTeamCode(code) || MatchErrorTip.match_error.forNumber(code) != null
                ? MatchOutcome.REJECTED : MatchOutcome.UNKNOWN_CODE;
    }

    private Timer timer(String method, RequestResult result) {
        String key = method + '\0' + result.name();
        Timer timer = requests.get(key);
        if (timer == null) {
            timer = requests.computeIfAbsent(key, k -> Timer.builder(REQUESTS)
                    .description("Latency and result of client team requests, from acceptance to reply, including the wait in the work queue")
                    .tag("method", method).tag("result", tagValue(result))
                    .serviceLevelObjectives(LATENCY_BUCKETS)
                    .register(registry));
        }
        return timer;
    }

    static String tagValue(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
