package com.game.payment.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.workshard.WorkShard;
import com.game.payment.PaymentH2;
import com.game.payment.store.PaymentRecords.TxnRecord;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 到点扫描按工作分片取：从随机一片起，片内先到点的先取，取满一批就停。 */
class JdbcPaymentStoreDueScanTest {

    private JdbcPaymentStore store;

    @BeforeEach
    void setUp() throws Exception {
        store = new JdbcPaymentStore(PaymentH2.open());
    }

    @Test
    void 积压再多每一片都轮得到_片内先到点的先取() {
        for (int shard : new int[] {3, 20, 50}) {
            for (int i = 0; i < 5; i++) {
                store.insertTxn(pending(shard, i, 1_000L - i));
            }
        }
        Set<Integer> served = new HashSet<>();
        for (int round = 0; round < 200; round++) { // 每轮只够取一片：总从同一片起的话，另外两片永远轮不到
            List<TxnRecord> batch = store.dueMallTxns(2_000L, 4);
            assertThat(batch).extracting(TxnRecord::nextAttemptMs).containsExactly(996L, 997L, 998L, 999L);
            served.add(WorkShard.shardOf(batch.get(0).txnLo()));
        }
        assertThat(served).containsExactlyInAnyOrder(3, 20, 50);

        assertThat(store.dueMallTxns(2_000L, 100)).hasSize(15).doesNotHaveDuplicates();
        assertThat(store.dueFinalize(2_000L, 100)).hasSize(15).doesNotHaveDuplicates();
        assertThat(store.dueMallTxns(995L, 100)).isEmpty();
    }

    @Test
    void 最老待办取建单最早的一笔_没有待办时为零() {
        assertThat(store.oldestMallPendingMs()).isZero();
        store.insertTxn(pending(7, 0, 5_000L));
        store.insertTxn(pending(60, 0, 4_000L));
        assertThat(store.oldestMallPendingMs()).isEqualTo(4_000L);
        assertThat(store.oldestFinalizePendingMs()).isEqualTo(4_000L);
    }

    @Test
    void 按时间扫的索引由片号打头() throws Exception {
        Matcher index = Pattern.compile("INDEX (\\w+) \\(([^)]+)\\)").matcher(PaymentH2.schema());
        List<String> scans = new ArrayList<>();
        while (index.find()) {
            String columns = index.group(2);
            if (columns.endsWith("_ms") && !columns.startsWith("spender_hi,")) { // 按人查额度的那条由高基数列打头
                scans.add(columns.substring(0, columns.indexOf(',')));
            }
        }
        assertThat(scans).hasSize(3).containsOnly("work_shard");
    }

    /** 等着推给商城、也等着渠道收尾的一笔付款，落在指定的片上；建单时刻与到点时刻相同。 */
    private static TxnRecord pending(int shard, int seq, long dueMs) {
        long txnLo = shard + (long) WorkShard.SHARDS * seq;
        return new TxnRecord(1, 9L, txnLo, "txn-" + txnLo, 0L, 0L, "", 1001L, 600L, "CNY", dueMs,
                PaymentRecords.MALL_PENDING, "", 0, dueMs, "",
                PaymentRecords.REFUND_NONE, "", "", 0L, 0, 0L, "",
                dueMs, dueMs, 0, dueMs, 0, 1, "", "", 0L, "",
                PaymentRecords.FINALIZE_PENDING, dueMs, "");
    }
}
