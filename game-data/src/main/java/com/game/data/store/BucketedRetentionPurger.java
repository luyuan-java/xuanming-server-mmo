package com.game.data.store;

import com.game.data.consume.AuditTopicScalingPolicy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 审计表按 {@code (表, 桶 0..15)} 分布式互斥锁（MySQL {@code GET_LOCK}）分工清理过期行（主仓缺口清单第 15 条）：
 * 多个 {@code game-data} 副本各自争抢不同分桶，跳过被其他副本持锁的桶，绝不一起删同一批最老的行。
 */
public final class BucketedRetentionPurger {

    private static final Logger log = LoggerFactory.getLogger(BucketedRetentionPurger.class);

    /** 分桶清理锁抽象（生产用 MySQL {@code GET_LOCK(key, 0)}，单测可注入内存锁）。 */
    public interface ShardLock {
        /**
         * 尝试非阻塞获取指定 {@code lockName} 并在持有期间执行 {@code body}，结束必释放。取锁本身出错抛异常，不能当成「别人持有」。
         * @return {@code true} = 成功拿锁并执行完成；{@code false} = 已被其他副本持有而跳过。
         */
        boolean withNonBlockingLock(String lockName, Runnable body);

        static ShardLock mysqlGetLock(DataSource dataSource) {
            Objects.requireNonNull(dataSource, "dataSource");
            return (lockName, body) -> {
                try (Connection c = dataSource.getConnection()) {
                    String scopedName = scopedName(lockName, c.getCatalog());
                    boolean acquired = false;
                    try (PreparedStatement ps = c.prepareStatement("SELECT GET_LOCK(?, 0)")) {
                        ps.setString(1, scopedName);
                        try (ResultSet rs = ps.executeQuery()) {
                            acquired = rs.next() && rs.getInt(1) == 1;
                            if (!acquired && rs.wasNull()) {
                                throw new SQLException("GET_LOCK returned NULL (server error or session killed)");
                            }
                        }
                    }
                    if (!acquired) {
                        return false;
                    }
                    try {
                        body.run();
                        return true;
                    } finally {
                        try (PreparedStatement rel = c.prepareStatement("SELECT RELEASE_LOCK(?)")) {
                            rel.setString(1, scopedName);
                            rel.executeQuery();
                        } catch (SQLException ignored) {
                            // 释放失败多半是连接已断，MySQL 随会话结束自动放锁
                        }
                    }
                } catch (SQLException e) {
                    throw new IllegalStateException("audit purge lock " + lockName + " failed", e);
                }
            };
        }

        /** {@code GET_LOCK} 的名字在整个 MySQL 实例内共用、至多 64 个字符：带上库名，同一实例上别的部署才不会互相挡住。 */
        static String scopedName(String lockName, String database) {
            String name = lockName + ":" + database;
            return name.length() <= 64 ? name : name.substring(0, 64);
        }
    }

    @FunctionalInterface
    public interface ShardBatchDelete {
        int deleteOlderThanInShard(int shard, long before, int limit);
    }

    /** 读一个桶里还留着的最老一条过期行的时刻（过期的判据与 {@link ShardBatchDelete} 相同）；没有为 null。 */
    @FunctionalInterface
    public interface ShardOldestExpired {
        Long oldestExpiredInShard(int shard, long before);
    }

    /** 一轮清理的结果：{@code failedShards} = 取锁或删除出错而没清完的桶（被别的副本占着的不算）。 */
    public record Round(long deleted, int failedShards) {
    }

    private final ShardLock lock;
    private final int startOffset;

    public BucketedRetentionPurger(ShardLock lock, int startOffset) {
        this.lock = Objects.requireNonNull(lock, "lock");
        this.startOffset = Math.floorMod(startOffset, AuditTopicScalingPolicy.SHARD_COUNT);
    }

    public static String lockKey(String table, int shard) {
        return "audit_purge:" + table + ":" + shard;
    }

    /** 轮询全部 16 个分桶：拿到某桶锁才分批清理该桶，被别处锁住的桶直接跳过；一个桶出错只计数，不耽误别的桶。 */
    public Round purgeAllShards(String table, long before, int batchLimit, BooleanSupplier keepRunning,
                                Runnable betweenBatches, ShardBatchDelete deleter) {
        long[] total = {0L};
        int failed = 0;
        for (int i = 0; i < AuditTopicScalingPolicy.SHARD_COUNT && keepRunning.getAsBoolean(); i++) {
            int shard = (startOffset + i) % AuditTopicScalingPolicy.SHARD_COUNT;
            try {
                lock.withNonBlockingLock(lockKey(table, shard), () -> {
                    int deleted;
                    do {
                        deleted = deleter.deleteOlderThanInShard(shard, before, batchLimit);
                        total[0] += deleted;
                        if (deleted == batchLimit && betweenBatches != null) {
                            betweenBatches.run();
                        }
                    } while (keepRunning.getAsBoolean() && deleted == batchLimit);
                });
            } catch (RuntimeException e) {
                failed++;
                log.warn("audit purge of {} shard {} failed, retrying next round: {}", table, shard, e.toString());
            }
        }
        return new Round(total[0], failed);
    }

    /** 这张表清到了哪一刻：各桶还留着的最老一条过期行里最早的时刻；一条都不剩就是 {@code before} 本身。 */
    public static long purgedUntil(long before, ShardOldestExpired reader) {
        long until = before;
        for (int shard = 0; shard < AuditTopicScalingPolicy.SHARD_COUNT; shard++) {
            Long left = reader.oldestExpiredInShard(shard, before);
            if (left != null) {
                until = Math.min(until, left);
            }
        }
        return until;
    }
}
