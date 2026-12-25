package com.game.audit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PaidToTest {

    /** game-data 按 MARKER 在库里筛，排障的人照字段名读：两头都钉住。 */
    @Test
    void 附加信息带收款玩家与数额_uint64写成十进制字符串() {
        assertThat(PaidTo.extra("cosmetic_gift", -1L, 80))
                .isEqualTo("{\"operation\":\"cosmetic_gift\",\"paid_to\":\"18446744073709551615\",\"paid_amount\":\"80\"}")
                .contains(PaidTo.MARKER);
    }
}
