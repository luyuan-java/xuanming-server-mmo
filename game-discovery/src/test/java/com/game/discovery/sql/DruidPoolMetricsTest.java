package com.game.discovery.sql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.alibaba.druid.pool.DruidDataSource;
import io.micrometer.core.instrument.FunctionTimer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

class DruidPoolMetricsTest {

    @Test
    void 在用_上限_排队次数与时长按池名导出_别的池不管() {
        DruidDataSource pool = mock(DruidDataSource.class);
        when(pool.getActiveCount()).thenReturn(3);
        when(pool.getMaxActive()).thenReturn(8);
        when(pool.getNotEmptyWaitCount()).thenReturn(5L);
        when(pool.getNotEmptyWaitNanos()).thenReturn(2_500_000_000L);
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerSingleton("dataSource", pool);
        beans.registerSingleton("otherPool", mock(DataSource.class));
        SimpleMeterRegistry meters = new SimpleMeterRegistry();

        new DruidPoolMetrics(beans).bindTo(meters);

        assertThat(meters.getMeters()).hasSize(3).allMatch(meter -> "dataSource".equals(meter.getId().getTag("pool")));
        assertThat(meters.get("game.sql.pool.active").gauge().value()).isEqualTo(3);
        assertThat(meters.get("game.sql.pool.max").gauge().value()).isEqualTo(8);
        FunctionTimer wait = meters.get("game.sql.pool.wait").functionTimer();
        assertThat(wait.count()).isEqualTo(5);
        assertThat(wait.totalTime(TimeUnit.SECONDS)).isEqualTo(2.5);
    }
}
