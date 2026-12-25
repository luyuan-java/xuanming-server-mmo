package com.game.scene.world;

import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 服务器压力监测（主仓 {@code spatial/system/aoi_load.h} 的 {@code AoiLoadMonitor}，规则见主仓 {@code docs/design/aoi-directed-interest.md}
 * 「服务器压力」）：每个模拟步报一次耗时，利用率 = 耗时 / 步长，指数平均以后换成 0～{@value #LEVELS} 档压力，
 * 压力决定每个观察者最多显示多少人。逻辑线程忙不过来时少显示、少同步几个，先保住模拟步不超时。
 *
 * <p>只看模拟步自己的耗时，处理客户端请求的时间不算。只在场景逻辑线程上使用。
 * shortcut: 阈值没有压测数据支撑，跑出 AOI 压测基线以后两版一起校准。
 */
final class AoiLoadMonitor {

    private static final Logger log = LoggerFactory.getLogger(AoiLoadMonitor.class);

    /** 每步的平滑权重：20 FPS 下时间常数约 1 秒。 */
    static final double SMOOTHING = 0.05;
    /** 压力最多每秒决定一次。 */
    static final long DECISION_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);
    /** 平滑利用率到这里之前压力为 0。 */
    static final double LOW_UTILIZATION = 0.5;
    /** 到这里压力最大。 */
    static final double HIGH_UTILIZATION = 0.9;
    static final int LEVELS = 10;
    /** 偏离当前档超过 3/4 档才换档，档位边界上的抖动不会让容量来回变。 */
    static final double HYSTERESIS_LEVELS = 0.75;
    /** 不受压时、压力最大时，服务器允许每个观察者显示的人数。 */
    static final int CAPACITY_MAX = 200;
    static final int CAPACITY_MIN = 20;

    private double smoothedUtilization;
    private long sinceDecisionNanos;
    private int level;

    /** 报一个模拟步的耗时。返回 true 表示到了做决定的时候，调用方把 {@link #serverCapacity()} 写进各场景。 */
    boolean observe(long stepNanos) {
        double utilization = Math.max(0, (double) stepNanos / SceneTicker.STEP_NANOS);
        smoothedUtilization += SMOOTHING * (utilization - smoothedUtilization);
        sinceDecisionNanos += SceneTicker.STEP_NANOS;
        if (sinceDecisionNanos < DECISION_INTERVAL_NANOS) {
            return false;
        }
        sinceDecisionNanos = 0;
        double scaled = LEVELS * Math.clamp(
                (smoothedUtilization - LOW_UTILIZATION) / (HIGH_UTILIZATION - LOW_UTILIZATION), 0.0, 1.0);
        if (Math.abs(scaled - level) > HYSTERESIS_LEVELS) {
            int previous = level;
            level = (int) Math.round(scaled);
            log.info("AOI pressure level changed: {} -> {} of {}, smoothed step utilization {}%", previous, level, LEVELS,
                    utilizationPercent());
        }
        return true;
    }

    /** 平滑后的模拟步耗时占步长的百分数。 */
    int utilizationPercent() {
        return (int) Math.round(smoothedUtilization * 100);
    }

    /** 当前压力的百分数：0 = 不受压，100 = 容量降到 {@value #CAPACITY_MIN}。 */
    int pressurePercent() {
        return level * 100 / LEVELS;
    }

    /** 当前压力下，服务器允许每个观察者显示的人数。 */
    int serverCapacity() {
        return CAPACITY_MAX - level * (CAPACITY_MAX - CAPACITY_MIN) / LEVELS;
    }
}
