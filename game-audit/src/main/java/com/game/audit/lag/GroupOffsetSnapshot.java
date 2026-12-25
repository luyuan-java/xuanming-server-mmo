package com.game.audit.lag;

import java.util.List;
import java.util.Objects;

/** broker 只读原件；offset 是位置差，不能当作精确的消息条数或 SQL 丢失条数。 */
public record GroupOffsetSnapshot(Target target, String topicId, List<Partition> partitions,
                                  long lag, long maxPartitionLag, long retentionGap,
                                  int uncommittedPartitions) {
    /** @param consumer 这个消费组在指标标签与日志里的名字：小写字母与下划线，写死在装配处，不从配置来 */
    public record Target(String consumer, String topic, int generation, String group, int partitionCount) {
        public Target {
            if (consumer == null || !consumer.matches("[a-z][a-z_]{0,31}")
                    || topic == null || topic.isBlank() || group == null || group.isBlank()
                    || generation < 1 || partitionCount < 1 || partitionCount > 256) {
                throw new IllegalArgumentException("invalid consumer group probe target: consumer=" + consumer + " topic=" + topic
                        + " generation=" + generation + " group=" + group + " partitions=" + partitionCount);
            }
        }
    }

    /** committed 为 null 表示无提交历史；此时从 beginning 计算现存积压，绝不据此证明历史无缺口。 */
    public record Partition(int partition, long beginning, Long committed, long end, long lag, Long retentionGap) {}

    public GroupOffsetSnapshot {
        Objects.requireNonNull(target, "target");
        if (topicId == null || topicId.isBlank() || partitions == null
                || partitions.size() != target.partitionCount() || lag < 0 || maxPartitionLag < 0
                || retentionGap < 0 || uncommittedPartitions < 0
                || uncommittedPartitions > target.partitionCount()) {
            throw new IllegalArgumentException("invalid consumer group offsets");
        }
        partitions = List.copyOf(partitions);
    }
}
