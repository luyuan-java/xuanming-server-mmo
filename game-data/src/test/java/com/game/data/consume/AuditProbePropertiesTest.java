package com.game.data.consume;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class AuditProbePropertiesTest {
    @Test void 默认配置持续探测且覆盖两目标预算() {
        var properties = new Binder(new MapConfigurationPropertySource(Map.of()))
                .bindOrCreate("game.data.audit-probe", AuditProbeProperties.class);
        assertThat(properties).isEqualTo(new AuditProbeProperties(Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofSeconds(90)));
    }

    @Test void 错误配置不能制造无界请求或长期陈值() {
        assertThatThrownBy(() -> new AuditProbeProperties(Duration.ZERO, Duration.ofSeconds(10), Duration.ofSeconds(90)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuditProbeProperties(Duration.ofSeconds(30), Duration.ofMinutes(2), Duration.ofMinutes(5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuditProbeProperties(Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofSeconds(40)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
