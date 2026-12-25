package com.game.discovery.presence;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.discovery.presence.HostedRoles.Homing;
import org.junit.jupiter.api.Test;

/** 归位信息的编码：scene 写、login 读，两边不同步发布。 */
class HostedRolesTest {

    @Test
    void 编码往返_无符号字段不丢高位() {
        Homing homing = new Homing(-1, 9, -2L, -3, 7, 1_800_003_600L, 1_800_000_000_123L);
        assertThat(homing.encode()).isEqualTo("v1:4294967295:9:18446744073709551614:4294967293:7:1800003600:1800000000123");
        assertThat(Homing.decode(homing.encode())).contains(homing);
        assertThat(homing.withOwnerEpoch(10)).isEqualTo(new Homing(-1, 10, -2L, -3, 7, 1_800_003_600L, 1_800_000_000_123L));
    }

    @Test
    void 版本不认识_字段缺失_身份为零都不认() {
        assertThat(Homing.decode("v2:3:9:5:205:7:1800003600:0")).isEmpty();
        assertThat(Homing.decode("v1:3:9:5:205:7:1800003600")).isEmpty();
        assertThat(Homing.decode("v1:3:9:5:0:7:1800003600:0")).isEmpty();
        assertThat(Homing.decode("v1:3:x:5:205:7:1800003600:0")).isEmpty();
    }
}
