package com.game.data.consume;

/**
 * 审计流水链路水平扩展规则（主仓缺口清单第 15 条，{@code docs/design/audit-pipeline-horizontal-scale-20261106.md}）：
 * <ul>
 *   <li>审计表按主键 {@code tx_id} / {@code snapshot_id} 幂等去重、落库不依赖分区内顺序，因此两张审计 topic 只许原地加分区，减分区必须换代；</li>
 *   <li>时间索引加分桶列 {@code shard = unsigned(id) % 16}（0..15），消除 TiDB 单调时间索引尾部写热点；</li>
 *   <li>单实例跨分区并行落库：两条消费循环平分连接池里除 {@value #RESERVED_CONNECTIONS} 条以外的部分，不够分时退回串行。</li>
 * </ul>
 */
public final class AuditTopicScalingPolicy {

    /** 审计表时间索引与分桶过期清理的固定桶数（0..15）。 */
    public static final int SHARD_COUNT = 16;
    /** 流水与快照各一条消费循环。 */
    private static final int CONSUMER_LOOPS = 2;
    /** 留给别处的连接：保留期清理 2 条（持锁一条、删行一条），发件箱转发 1 条，运维查询与作业 5 条。 */
    static final int RESERVED_CONNECTIONS = 8;

    private AuditTopicScalingPolicy() {
    }

    /** 计算无符号雪花号对应的分桶号（0..15）。 */
    public static int shardOf(long unsignedId) {
        return (int) Long.remainderUnsigned(unsignedId, SHARD_COUNT);
    }

    /** 一条消费循环并行落库的上限；1 = 整批串行。 */
    public static int maxDbConcurrency(int poolSize) {
        return Math.max(1, (poolSize - RESERVED_CONNECTIONS) / CONSUMER_LOOPS);
    }
}
