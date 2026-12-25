package com.game.gateway.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/** 排队时长的起服校验：条目空闲有效期 1 s 到 24 h（令牌先过期，再长没有意义），放行有效期至少 1 ms（不足会取整成 0，放行槽写不进去）。 */
class QueueSettingsTest {

    private static QueueSettings of(Duration entryTtl, Duration admitTtl) {
        return new QueueSettings(true, entryTtl, admitTtl, null, null, null, null, null);
    }

    @Test
    void 边界内通过_越界拒绝起服() {
        assertThat(of(null, null).entryTtl()).isEqualTo(Duration.ofHours(1));
        assertThat(of(Duration.ofSeconds(1), Duration.ofMillis(1)).admitTtl()).isEqualTo(Duration.ofMillis(1));
        assertThat(of(Duration.ofHours(24), null).admitTtl()).isEqualTo(Duration.ofSeconds(60));
        for (Duration entryTtl : new Duration[] {Duration.ofMillis(999), Duration.ZERO, Duration.ofHours(-1), Duration.ofHours(24).plusMillis(1)}) {
            assertThatThrownBy(() -> of(entryTtl, null)).as("entry-ttl %s", entryTtl).isInstanceOf(IllegalArgumentException.class);
        }
        for (Duration admitTtl : new Duration[] {Duration.ofNanos(999_999), Duration.ZERO, Duration.ofSeconds(-1)}) {
            assertThatThrownBy(() -> of(null, admitTtl)).as("admit-ttl %s", admitTtl).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
