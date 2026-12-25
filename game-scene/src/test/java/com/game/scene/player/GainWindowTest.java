package com.game.scene.player;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class GainWindowTest {

    private static final long SECOND = 1_000_000_000L;
    private static final long WINDOW = 600 * SECOND;

    @Test
    void 剪掉窗口外的_边界上的保留_次数与累计随之减少() {
        GainWindow w = new GainWindow();
        gain(w, 0, 10);
        gain(w, 100 * SECOND, 20);
        assertThat(w.count()).isEqualTo(2);
        assertThat(w.total()).isEqualTo(30);

        gain(w, 600 * SECOND, 1);
        assertThat(w.count()).as("距第一次正好一个窗口：保留").isEqualTo(3);

        gain(w, 600 * SECOND + 1, 2);
        assertThat(w.count()).isEqualTo(3);
        assertThat(w.total()).isEqualTo(23);
    }

    @Test
    void 累计饱和不回绕_剪枝后按剩余重算() {
        GainWindow w = new GainWindow();
        gain(w, 0, Long.MAX_VALUE - 1);
        gain(w, SECOND, 5);
        assertThat(w.total()).isEqualTo(Long.MAX_VALUE);
        gain(w, 2 * SECOND, 5);
        assertThat(w.total()).isEqualTo(Long.MAX_VALUE);

        gain(w, WINDOW + SECOND / 2, 7);
        assertThat(w.count()).isEqualTo(3);
        assertThat(w.total()).isEqualTo(17);
    }

    @Test
    void 单调时钟取负值也按差值剪枝() {
        GainWindow w = new GainWindow();
        long start = Long.MIN_VALUE + 10;
        gain(w, start, 1);
        gain(w, start + WINDOW + 1, 1);
        assertThat(w.count()).isEqualTo(1);
    }

    /** 与 GainAnomalyDetector 同一次序：先剪枝再记。 */
    private static void gain(GainWindow w, long now, long amount) {
        w.prune(now, WINDOW);
        w.append(now, amount);
    }
}
