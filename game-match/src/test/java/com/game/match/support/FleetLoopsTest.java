package com.game.match.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.release.ReleaseTrack;
import com.game.common.workshard.LoopLiveness;
import com.game.discovery.workshard.LoopLivenessMeters;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class FleetLoopsTest {

    @Test
    void 金丝雀副本不跑_活性读数一并摘掉_稳定副本照跑() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        LoopLiveness loop = LoopLivenessMeters.bind(registry, new LoopLiveness("match", "purge"));

        assertThat(FleetLoops.runHere(ReleaseTrack.STABLE, loop, null)).isTrue();
        assertThat(registry.find(LoopLivenessMeters.METRIC_LAST_COMPLETED).gauge()).isNotNull();

        assertThat(FleetLoops.runHere(ReleaseTrack.CANARY, loop, null)).isFalse();
        assertThat(registry.find(LoopLivenessMeters.METRIC_LAST_COMPLETED).gauge()).as("停摆告警不该再看它").isNull();
    }
}
