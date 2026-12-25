package com.game.discovery.sql;

import com.alibaba.druid.pool.DruidDataSource;
import io.micrometer.core.instrument.FunctionTimer;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.springframework.beans.factory.ListableBeanFactory;

/**
 * Druid 连接池的占用与排队（同主仓 {@code go/shared/sqlpoolstats}）：Spring Boot 自带的池指标不认 Druid，池用满或借连接排长队时原先没有任何读数。
 * 标签只有池名（bean 名），服务由抓取目标标签 {@code job} 区分。
 *
 * <p>单独成类：Druid 在本模块是可选依赖，写进 {@link AuthorityDataSourcePolicy} 会让只用 Hikari 的商城在反射装配类时缺类。
 */
final class DruidPoolMetrics implements MeterBinder {

    private final ListableBeanFactory beans;

    DruidPoolMetrics(ListableBeanFactory beans) {
        this.beans = beans;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        beans.getBeansOfType(DataSource.class).forEach((name, source) -> {
            if (!(source instanceof DruidDataSource pool)) {
                return;
            }
            Gauge.builder("game.sql.pool.active", pool, DruidDataSource::getActiveCount)
                    .description("Connections currently borrowed from the pool")
                    .tag("pool", name).register(registry);
            Gauge.builder("game.sql.pool.max", pool, DruidDataSource::getMaxActive)
                    .description("Upper limit of connections in the pool")
                    .tag("pool", name).register(registry);
            // 池里没有空闲连接时的每一次等待，含等一条新连接建好；一直高说明池不够用，或库慢、连接还得慢
            FunctionTimer.builder("game.sql.pool.wait", pool, DruidDataSource::getNotEmptyWaitCount,
                            DruidDataSource::getNotEmptyWaitNanos, TimeUnit.NANOSECONDS)
                    .description("Waits for a connection while the pool had no idle one")
                    .tag("pool", name).register(registry);
        });
    }
}
