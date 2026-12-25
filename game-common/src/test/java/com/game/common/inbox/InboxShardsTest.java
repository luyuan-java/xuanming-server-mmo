package com.game.common.inbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** 钉住 shard = mix64(player_id) % 64：改公式或模数等于改全部存量行的主键。期望值与 mmorpg shard_test.go 相同。 */
class InboxShardsTest {

    @Test
    void 分片公式金样() {
        assertThat(InboxShards.SHARD_COUNT).isEqualTo(64);
        Map<Long, Integer> golden = Map.of(0L, 0, 1L, 37, 2L, 10, 63L, 21, 64L, 19, 65L, 43, 12345L, 17, Long.MIN_VALUE + 5, 26, -1L, 59);
        golden.forEach((player, shard) -> assertThat(InboxShards.rowShard(player)).as(Long.toUnsignedString(player)).isEqualTo(shard));
    }

    @Test
    void mix64就是splitmix64的终结函数() {
        long gamma = 0x9e3779b97f4a7c15L;
        assertThat(InboxShards.mix64(gamma)).isEqualTo(0xe220a8397b1dcdafL);
        assertThat(InboxShards.mix64(2 * gamma)).isEqualTo(0x6e789e6aa1b965f4L);
        assertThat(InboxShards.mix64(1)).isEqualTo(0x5692161d100b05e5L);
    }
}
