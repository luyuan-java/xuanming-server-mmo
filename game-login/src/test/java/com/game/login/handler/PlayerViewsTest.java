package com.game.login.handler;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.zone.MergedZoneResolver;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PlayerViewsTest {
    @Test
    void removedAppearanceIsHiddenWithoutChangingRows() {
        var removed = LoginHandlerTest.row(1, "robot", "removed");
        removed.setAppearanceId("06_thunder_caster_boy");
        var removedAlso = LoginHandlerTest.row(4, "robot", "removed4");
        removedAlso.setAppearanceId("17_ghost_script_calligrapher_boy");
        var legacy = LoginHandlerTest.row(2, "robot", "legacy");
        legacy.setAppearanceId(null);
        var active = LoginHandlerTest.row(3, "robot", "active");
        active.setAppearanceId("05_celestial_musician_girl");
        var rows = List.of(removed, removedAlso, legacy, active);
        assertThat(PlayerViews.wrapAll(rows, MergedZoneResolver.of(Map.of()))).extracting(v -> v.getPlayer().getPlayerId())
                .containsExactly(2L, 3L);
        assertThat(rows).hasSize(4);
    }

    @Test
    void 合服之后给客户端的是最终区_存储行不动() {
        var merged = LoginHandlerTest.row(1, "robot", "source");
        merged.setZoneId(5);
        var other = LoginHandlerTest.row(2, "robot", "other");
        other.setZoneId(9);
        assertThat(PlayerViews.wrapAll(List.of(merged, other), MergedZoneResolver.of(Map.of(5, 6, 6, 7))))
                .extracting(v -> v.getPlayer().getZoneId()).containsExactly(7, 9);
        assertThat(merged.getZoneId()).isEqualTo(5);
    }
}
