package com.game.discovery.workshard;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;

/**
 * 后台循环隔一阵算一次的读数，多久没算成功了（同主仓 {@code go/shared/gaugefresh}）。
 *
 * <p>循环停了、没有副本当选、或每次查库都失败时，读数停在旧值或 0 上，直接读它的告警从此不响。这里给每个这样的读数报两个数，
 * 通用规则 {@code GameGaugeReadingStale} 拿同一命名空间里最近的一次来比。值本身是时刻的、抓取时现算的读数不用它。
 * <ul>
 *   <li>每个可能算它的副本起循环时都登记，没当选的也登记；功能关着、不会起循环的不要登记，否则告警一直响；</li>
 *   <li>进程起来时报 0，不报当前时刻，否则每次发版都把计时清零。所以第一次算出来要在规则的 15 分钟之内；</li>
 *   <li>卸任、停机不清零：没人接手，它自己会变老。</li>
 * </ul>
 */
public final class GaugeFreshness {

    static final String LAST_SUCCESS = "game.gauge.refresh.last.success.epoch_seconds";
    static final String MAX_AGE = "game.gauge.refresh.max.age.seconds";

    private volatile long lastSuccessEpochSeconds;

    private GaugeFreshness() {
    }

    /**
     * 登记一个读数。
     *
     * @param reading 「服务名.读数名」，只用代码里写死的字面量（它是指标标签）
     * @param maxAge  多久没有任何副本算出来就算读不到
     */
    public static GaugeFreshness expect(MeterRegistry registry, String reading, Duration maxAge) {
        GaugeFreshness freshness = new GaugeFreshness();
        long maxAgeSeconds = maxAge.toSeconds();
        Gauge.builder(LAST_SUCCESS, () -> freshness.lastSuccessEpochSeconds)
                .description("Unix time at which this replica last recomputed the named reading, 0 if it has not done so since it started; aggregate with max")
                .tag("reading", reading).register(registry);
        Gauge.builder(MAX_AGE, () -> maxAgeSeconds)
                .description("How long the named reading may go without a successful recomputation on any replica before the alerts reading it are blind")
                .tag("reading", reading).register(registry);
        return freshness;
    }

    /** 这一轮算成功、读数写好之后调用；算失败、没当选的那一轮不调用。 */
    public void refreshed() {
        lastSuccessEpochSeconds = System.currentTimeMillis() / 1000;
    }
}
