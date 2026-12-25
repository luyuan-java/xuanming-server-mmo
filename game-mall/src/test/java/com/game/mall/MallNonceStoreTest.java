package com.game.mall;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.workshard.WorkShard;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

class MallNonceStoreTest {

    @Test
    void 过期nonce由定时任务分批清_鉴权不清理_未过期行不受影响() {
        try (var db = new MallTestDatabase()) {
            var nonces = new MallNonceStore(db.jdbc, new DataSourceTransactionManager(db.source), MallTestDatabase.properties());
            long now = System.currentTimeMillis();
            int expired = MallNonceStore.PRUNE_BATCH + 20;
            for (int i = 0; i < expired; i++) { seed(db, "expired-" + i, 1000L + i); }
            for (int i = 0; i < 5; i++) { seed(db, "fresh-" + i, now + 600_000L + i); }

            nonces.claim("gateway", "live-0", now);
            assertThat(count(db, "<", now)).as("鉴权路径不做清理").isEqualTo(expired);
            assertThat(nonces.pruneExpired()).as("一批至多 PRUNE_BATCH 行").isEqualTo(MallNonceStore.PRUNE_BATCH);
            assertThat(count(db, "<", now)).isEqualTo(20);
            nonces.runPruneExpired();
            assertThat(count(db, "<", now)).isZero();
            assertThat(count(db, ">=", now)).isEqualTo(6);

            // 重放被拒 409，超窗被拒 401
            assertThatThrownBy(() -> nonces.claim("gateway", "live-0", now))
                    .isInstanceOfSatisfying(MallException.class, e -> assertThat(e.status()).isEqualTo(409));
            assertThatThrownBy(() -> nonces.claim("gateway", "stale-ts", now - 600_000L))
                    .isInstanceOfSatisfying(MallException.class, e -> assertThat(e.status()).isEqualTo(401));
        }
    }

    private static void seed(MallTestDatabase db, String nonce, long expiresMs) {
        db.jdbc.update("INSERT INTO commerce_request_nonce(caller_role,nonce,work_shard,expires_ms) VALUES (?,?,?,?)",
                "gateway", nonce.getBytes(StandardCharsets.US_ASCII), WorkShard.shardOf(expiresMs), expiresMs);
    }

    private static int count(MallTestDatabase db, String comparison, long now) {
        return db.jdbc.queryForObject("SELECT COUNT(*) FROM commerce_request_nonce WHERE expires_ms" + comparison + "?", Integer.class, now);
    }
}
