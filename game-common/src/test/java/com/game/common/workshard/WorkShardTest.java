package com.game.common.workshard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** 验证 64 片 HRW 分工的顺序无关性、均匀分布、成员表为空/过期保活与 SQL 过滤生成。 */
class WorkShardTest {

    @Test
    void HRW归属与成员顺序无关且64片均匀覆盖() {
        List<String> m1 = List.of("node-a", "node-b", "node-c");
        List<String> m2 = List.of("node-c", "node-a", "node-b");
        Map<String, Integer> counts = new HashMap<>();
        for (int s = 0; s < WorkShard.SHARDS; s++) {
            String key = WorkShard.shardKey("trade_commerce", s);
            String o1 = WorkShard.owner(key, m1);
            String o2 = WorkShard.owner(key, m2);
            assertThat(o1).isEqualTo(o2).isIn(m1);
            counts.merge(o1, 1, Integer::sum);
        }
        assertThat(counts.keySet()).containsExactlyInAnyOrderElementsOf(m1);
        assertThat(counts.values().stream().mapToInt(Integer::intValue).sum()).isEqualTo(WorkShard.SHARDS);
        // 增删副本只迁移该副本名下的片，其余片归属不变
        List<String> shrunk = List.of("node-a", "node-b");
        for (int s = 0; s < WorkShard.SHARDS; s++) {
            String key = WorkShard.shardKey("trade_commerce", s);
            String before = WorkShard.owner(key, m1);
            String after = WorkShard.owner(key, shrunk);
            if (!"node-c".equals(before)) {
                assertThat(after).isEqualTo(before);
            }
        }
    }

    @Test
    void 成员表为空或过期回落全片_不在非空表内返回零片_正常分片产出MOD条件() {
        AtomicLong now = new AtomicLong(1_000L);
        WorkShard.Membership membership = new WorkShard.Membership(30_000L, now::get);
        membership.setSelf("node-a");

        // 未读到成员表 -> 保活做全片
        assertThat(membership.sqlFilter("trade", "commerce_id").isAll()).isTrue();

        // 成员表含本副本与另两副本 -> 子集 MOD(...,64) IN(...)
        membership.updateMembers(List.of("node-a", "node-b", "node-c"));
        WorkShard.SqlFilter subset = membership.sqlFilter("trade", "commerce_id");
        assertThat(subset.isAll()).isFalse();
        assertThat(subset.isNone()).isFalse();
        assertThat(subset.sql()).startsWith("MOD(commerce_id,64) IN(");
        assertThat(subset.args()).hasSizeBetween(1, 63);

        // 本副本未在非空成员表内（刚启动或丢租约）-> 不做任何片 (1=0)
        membership.updateMembers(List.of("node-b", "node-c"));
        assertThat(membership.sqlFilter("trade", "commerce_id").isNone()).isTrue();

        // 超过 30 秒过期 -> 回落全片保活
        now.addAndGet(30_001L);
        assertThat(membership.sqlFilter("trade", "commerce_id").isAll()).isTrue();

        // 无符号取模兼容高位 bit63 置位 ID
        assertThat(WorkShard.shardOf(-1L)).isEqualTo((int) Long.remainderUnsigned(-1L, 64L));
    }

    /** 片数是十几张表的分区数，片号存在十几张表的 work_shard 列里：上线后改不了（docs/design/launch-irreversible-parameters.md 1.12、1.13）。 */
    @Test
    void 片数与片号的字面金样() {
        assertThat(WorkShard.SHARDS).isEqualTo(64);
        Map.of(0L, 0, 1L, 1, 63L, 63, 64L, 0, 1001L, 41, 2_558_316_640_067_307_269L, 5, Long.MIN_VALUE, 0, -1L, 63)
                .forEach((id, shard) -> assertThat(WorkShard.shardOf(id)).as(Long.toUnsignedString(id)).isEqualTo(shard));
    }

    @Test
    void 片号列条件逐个列出负责的片_全部片都归也不省() {
        String all64 = "work_shard IN(" + String.join(",", Collections.nCopies(64, "?")) + ")";
        List<Object> every = new ArrayList<>(IntStream.range(0, 64).boxed().toList());
        for (WorkShard.SqlFilter all : List.of(WorkShard.shardColumnFilter(null, "k", "work_shard"),
                WorkShard.shardColumnFilter(key -> true, "k", "work_shard"), WorkShard.allShardsColumnFilter("work_shard"))) {
            assertThat(all.sql()).isEqualTo(all64);
            assertThat(all.args()).isEqualTo(every);
        }
        assertThat(WorkShard.shardColumnFilter(key -> false, "k", "work_shard").isNone()).isTrue();
        WorkShard.SqlFilter some = WorkShard.shardColumnFilter(Set.of("k:3", "k:40")::contains, "k", "work_shard");
        assertThat(some.sql()).isEqualTo("work_shard IN(?,?)");
        assertThat(some.args()).isEqualTo(List.of(3, 40));
        assertThat(some.argsThen(9L, "x")).as("片号在前，语句其余实参在后").containsExactly(3, 40, 9L, "x");
        assertThat(some.from("trade_commerce", "work_shard", true)).as("用片号列的表不分区").isEqualTo("trade_commerce");
    }

    @Test
    void 片号转一圈从哪一片起每一片都恰好排到一次_各段片号升序() {
        for (int first : new int[] {0, 1, 40, WorkShard.SHARDS - 1}) {
            List<WorkShard.SqlFilter> ring = WorkShard.shardColumnRing("work_shard", first);
            assertThat(ring).hasSizeLessThanOrEqualTo(2).allSatisfy(segment -> {
                assertThat(segment.sql()).startsWith("work_shard IN(");
                assertThat(segment.args()).isSortedAccordingTo((a, b) -> Integer.compare((Integer) a, (Integer) b));
            });
            assertThat(ring.stream().flatMap(segment -> segment.args().stream()).toList())
                    .hasSize(WorkShard.SHARDS).doesNotHaveDuplicates().startsWith(first);
        }
    }

    @Test
    void 只有取模的列就是分区列且库里真分了区才列分区() {
        WorkShard.SqlFilter some = WorkShard.sqlFilter(Set.of("k:3", "k:40")::contains, "k", "player_id");
        assertThat(some.from("mail_asset_op", "player_id", true)).isEqualTo("mail_asset_op PARTITION (p3,p40)");
        assertThat(some.from("mail_asset_op", "player_id", false)).as("MySQL 与 H2 没有分区").isEqualTo("mail_asset_op");
        assertThat(WorkShard.sqlFilter(Set.of("k:3")::contains, "k", "o.player_id").from("mail_asset_op", "player_id", true))
                .as("带表别名的列按列名比").isEqualTo("mail_asset_op PARTITION (p3)");
        assertThat(WorkShard.sqlFilter(Set.of("k:3")::contains, "k", "op_id").from("mail_asset_op", "player_id", true))
                .as("片号按别的列算时照片号列分区会漏行").isEqualTo("mail_asset_op");
        for (WorkShard.SqlFilter whole : List.of(WorkShard.SqlFilter.ALL, WorkShard.SqlFilter.NONE)) {
            assertThat(whole.from("mail_asset_op", "player_id", true)).isEqualTo("mail_asset_op");
        }
    }

    /** 调用方把实参接进自己的列表时，不能改到条件自己那一份：改到了，第二条语句绑定的就是错的片号，而且不报错。 */
    @Test
    void 条件交出去的实参列表不能被就地改() {
        for (WorkShard.SqlFilter filter : List.of(WorkShard.sqlFilter(Set.of("k:3", "k:40")::contains, "k", "player_id"),
                WorkShard.shardColumnFilter(Set.of("k:3", "k:40")::contains, "k", "work_shard"))) {
            assertThatThrownBy(() -> filter.args().add("cutoff")).isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> filter.args().set(0, 63)).isInstanceOf(UnsupportedOperationException.class);
            assertThat(filter.args()).isEqualTo(List.of(3, 40));
        }
        List<Object> source = new ArrayList<>(List.of(3, 40));
        WorkShard.SqlFilter copied = new WorkShard.SqlFilter("MOD(player_id,64) IN(?,?)", source);
        source.set(0, 63);
        assertThat(copied.args()).isEqualTo(List.of(3, 40));
    }
}
