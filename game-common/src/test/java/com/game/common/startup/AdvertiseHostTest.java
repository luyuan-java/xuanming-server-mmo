package com.game.common.startup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.RunMode;
import java.util.List;
import org.junit.jupiter.api.Test;

class AdvertiseHostTest {

    private static void check(String host, RunMode mode) {
        AdvertiseHost.mustPass("game-gate", "game.advertise-host", host, mode);
    }

    @Test
    void 监听全部网卡的写法不是地址_哪种模式都拒启() {
        for (String host : new String[] {null, "", "  ", "0.0.0.0", "::", "[::]", "0:0:0:0:0:0:0:0"}) {
            for (RunMode mode : RunMode.values()) {
                assertThatThrownBy(() -> check(host, mode)).as(host + " " + mode).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("game-gate").hasMessageContaining("game.advertise-host");
            }
        }
    }

    @Test
    void 回环地址只在生产模式拒启() {
        for (String host : List.of("127.0.0.1", "127.8.8.8", "localhost", "LOCALHOST", "::1", "[::1]", " 127.0.0.1 ")) {
            assertThatThrownBy(() -> check(host, RunMode.PROD)).as(host).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("GAME_ADVERTISE_HOST");
            assertThatCode(() -> check(host, RunMode.DEV)).as(host).doesNotThrowAnyException();
            assertThatCode(() -> check(host, RunMode.TEST)).as(host).doesNotThrowAnyException();
        }
    }

    @Test
    void 能连的地址与主机名放行_主机名不解析() {
        for (String host : List.of("10.1.2.3", "203.0.113.7", "game-gate", "gate.example.com", "fd00::1", "127.example.com")) {
            assertThatCode(() -> check(host, RunMode.PROD)).as(host).doesNotThrowAnyException();
        }
        assertThat(AdvertiseHost.isLoopback("this-host-does-not-exist.invalid")).isFalse();
    }
}
