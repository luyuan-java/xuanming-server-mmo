package com.game.common.id;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.workshard.WorkShard;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class SnowflakeTest {

    @Test
    void 原值同一毫秒内序号递增_跨毫秒归零_且带_worker() {
        assertThat(Snowflake.DEFAULT_EPOCH_MS).as("2026-01-01T00:00:00Z; never change it after launch").isEqualTo(1_767_225_600_000L);
        AtomicLong clock = new AtomicLong(Snowflake.DEFAULT_EPOCH_MS + 1000);
        Snowflake sf = new Snowflake(5, Snowflake.DEFAULT_EPOCH_MS, clock::get);
        long a = sf.nextId();
        long b = sf.nextId();
        assertThat(Snowflake.unmix(a)).isEqualTo(1000L << 22 | 5L << 12);
        assertThat(Snowflake.unmix(b)).isEqualTo(Snowflake.unmix(a) + 1);
        assertThat(Snowflake.workerOf(a)).isEqualTo(5);
        clock.incrementAndGet();
        assertThat(Snowflake.unmix(sf.nextId())).isEqualTo(1001L << 22 | 5L << 12);
    }

    /** 与 C++ / Go 的 MixID 同一份固定样例。发出第一个正式号以后这个函数不能再改，改了这条就红。 */
    @Test
    void 打散函数的固定样例_且可逆() {
        long[][] golden = {{0, 0}, {1, 2558316640067307269L}, {2, 6616413020432831626L}, {3, 2185194620014831856L},
                {100, 6504034234019148180L}, {16777216, 6406066033425044679L}, {16777217, 442559913109642155L},
                {4294967295L, 806922830091569532L}, {4294967296L, 6350277681932728639L},
                {436207616000000L, 1867450719239334575L}, {436207616000001L, 3294820914267284580L},
                {144115188075855871L, 1772925764027790080L}, {144115188075855872L, 5350149144691749192L},
                {Long.MAX_VALUE, 6514504133438201533L}};
        for (long[] pair : golden) {
            assertThat(Snowflake.mix(pair[0])).isEqualTo(pair[1]);
            assertThat(Snowflake.unmix(pair[1])).isEqualTo(pair[0]);
        }
    }

    /** 每毫秒至多一个号时原值的序号恒为 0：不打散的话 64 个分工片、64 个哈希分区都只用到第 0 个，主键也全写在末尾。 */
    @Test
    void 低频发号也均匀铺满分工片与主键区间() {
        AtomicLong clock = new AtomicLong(Snowflake.DEFAULT_EPOCH_MS + 1000);
        Snowflake sf = new Snowflake(5, Snowflake.DEFAULT_EPOCH_MS, clock::incrementAndGet);
        int[] perShard = new int[WorkShard.SHARDS];
        int[] perKeyRange = new int[16];
        for (int i = 0; i < 64_000; i++) {
            long id = sf.nextId();
            perShard[WorkShard.shardOf(id)]++;
            perKeyRange[(int) (id >>> 59)]++;
        }
        for (int count : perShard) assertThat(count).isBetween(900, 1100);
        for (int count : perKeyRange) assertThat(count).isBetween(3800, 4200);
    }

    @Test
    void 序号用尽时等到下一毫秒() {
        AtomicLong clock = new AtomicLong(Snowflake.DEFAULT_EPOCH_MS + 1000);
        AtomicLong calls = new AtomicLong();
        Snowflake sf = new Snowflake(1, Snowflake.DEFAULT_EPOCH_MS, () -> {
            // 同一毫秒内被调用足够多次后才推进时钟，模拟序号耗尽后的等待
            return calls.incrementAndGet() > 5000 ? clock.get() + 1 : clock.get();
        });
        Set<Long> ids = new HashSet<>();
        for (int i = 0; i < 4097; i++) {
            ids.add(sf.nextId());
        }
        assertThat(ids).hasSize(4097);
    }

    @Test
    void 大幅回拨拒绝发号() {
        AtomicLong clock = new AtomicLong(Snowflake.DEFAULT_EPOCH_MS + 1000);
        Snowflake sf = new Snowflake(1, Snowflake.DEFAULT_EPOCH_MS, clock::get);
        sf.nextId();
        clock.addAndGet(-(Snowflake.MAX_BACKWARD_MS + 1));
        assertThatThrownBy(sf::nextId).hasMessageContaining("时钟回拨");
    }

    @Test
    void worker_越界拒绝() {
        assertThatThrownBy(() -> new Snowflake(Snowflake.MAX_WORKER + 1)).isInstanceOf(IllegalArgumentException.class);
    }
}
