package com.game.common.startup;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class OpenFileLimitTest {

    @Test
    void 刚好够就放行_差一个就拒启_只有小写warn能豁免() {
        assertThat(OpenFileLimit.judge(5000 + 4096, 5000, null)).isNull();
        assertThat(OpenFileLimit.judge(5000 + 4095, 5000, null)).contains("9096 needed");
        assertThat(OpenFileLimit.judge(1024, 0, "enforce")).isNotNull();
        assertThat(OpenFileLimit.judge(1024, 5000, "WARN")).isNotNull();
        assertThat(OpenFileLimit.judge(1024, 5000, "warn")).isNull();
    }
}
