package com.game.discovery.workshard;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class GaugeFreshnessTest {

    @Test
    void 登记之后没算成功过报零_算成功记当前时刻() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        GaugeFreshness freshness = GaugeFreshness.expect(meters, "demo.backlog", Duration.ofMinutes(10));

        assertThat(gauge(meters, GaugeFreshness.MAX_AGE)).isEqualTo(600);
        assertThat(gauge(meters, GaugeFreshness.LAST_SUCCESS)).as("报当前时刻的话，每次发版都把计时清零").isZero();

        long before = System.currentTimeMillis() / 1000;
        freshness.refreshed();
        assertThat(gauge(meters, GaugeFreshness.LAST_SUCCESS)).isBetween((double) before, System.currentTimeMillis() / 1000.0);
    }

    private static double gauge(SimpleMeterRegistry meters, String name) {
        return meters.get(name).tag("reading", "demo.backlog").gauge().value();
    }
}
