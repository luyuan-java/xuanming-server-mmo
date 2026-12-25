package com.game.mall;

import com.game.common.workshard.WorkShard;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 签名的防重放事实保存在同一 SQL 权威域，不以各应用副本的本地时钟裁决有效窗口。 */
public final class MallNonceStore {
    private static final Logger LOG = LoggerFactory.getLogger(MallNonceStore.class);
    static final int PRUNE_BATCH = 500;
    private final JdbcTemplate jdbc;
    private final String databaseNow;
    private final String pruneOrder;
    private final TransactionTemplate transaction;

    public MallNonceStore(JdbcTemplate jdbc, PlatformTransactionManager manager, MallProperties properties) {
        this.jdbc = jdbc;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(5);
        boolean h2 = Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection ->
                connection.getMetaData().getDatabaseProductName().equals("H2")));
        databaseNow = h2 ? "CAST(EXTRACT(EPOCH FROM CURRENT_TIMESTAMP())*1000 AS BIGINT)"
                : properties.requireTidb() ? "(TIDB_CURRENT_TSO() >> 18)"
                : "CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS SIGNED)";
        pruneOrder = h2 ? "" : " ORDER BY work_shard,expires_ms"; // H2 的 DELETE 不支持 ORDER BY
        jdbc.setQueryTimeout(5);
    }

    public void claim(String role, String nonce, long signedAtMs) {
        transaction.executeWithoutResult(status -> claimInTransaction(role, nonce, signedAtMs));
    }

    private void claimInTransaction(String role, String nonce, long signedAtMs) {
        byte[] key = nonce.getBytes(StandardCharsets.US_ASCII);
        // JDBC延迟BEGIN时只设置autoCommit=false仍会得到TSO=0；先实际读当前主键启动事务。
        // 不加锁、不争共享热行，最终由同事务唯一约束消费nonce。
        jdbc.query("SELECT nonce FROM commerce_request_nonce WHERE caller_role=? AND nonce=?",
                (row, index) -> row.getBytes(1), role, key);
        Long transactionNow = jdbc.queryForObject("SELECT " + databaseNow, Long.class);
        if (transactionNow == null || transactionNow <= 0) {
            throw new MallException(503, "认证数据库时钟不可用");
        }
        // 过签名窗口后再保留 10 分钟，覆盖数据库锁等待。
        try {
            int changed = jdbc.update("INSERT INTO commerce_request_nonce(caller_role,nonce,work_shard,expires_ms) SELECT ?,?,?,? WHERE ?>="
                            + databaseNow + "-120000 AND ?<=" + databaseNow + "+120000",
                    role, key, WorkShard.shardOf(Arrays.hashCode(key)), signedAtMs + 720_000, signedAtMs, signedAtMs);
            if (changed != 1) {
                throw new MallException(401, "签名请求已过期");
            }
        } catch (DuplicateKeyException replay) {
            throw new MallException(409, "签名请求已使用，请以新nonce重试原业务请求号");
        }
    }

    /** 定时分批清理过期 nonce，不让鉴权热路径承担跨副本的锁等待；一批清满就接着清，最多 20 批。 */
    @Scheduled(fixedDelay = 10_000, initialDelay = 10_000)
    void runPruneExpired() {
        try {
            for (int batch = 0; batch < 20 && pruneExpired() == PRUNE_BATCH; batch++) { }
        } catch (RuntimeException failed) {
            LOG.warn("scheduled nonce cleanup failed: type={}", failed.getClass().getSimpleName());
        }
    }

    int pruneExpired() {
        Integer deleted = transaction.execute(status -> {
            // 与 claim 相同：先真读一次表，TiDB 的事务时间才不是 0。
            jdbc.queryForList("SELECT expires_ms FROM commerce_request_nonce LIMIT 1");
            Long now = jdbc.queryForObject("SELECT " + databaseNow, Long.class);
            if (now == null || now <= 0) {
                return 0;
            }
            int left = PRUNE_BATCH;
            for (WorkShard.SqlFilter shards : WorkShard.shardColumnRing("work_shard")) {
                if (left > 0) {
                    left -= jdbc.update("DELETE FROM commerce_request_nonce WHERE " + shards.sql() + " AND expires_ms<?"
                            + pruneOrder + " LIMIT ?", shards.argsThen(now, left));
                }
            }
            return PRUNE_BATCH - left;
        });
        return deleted == null ? 0 : deleted;
    }
}
