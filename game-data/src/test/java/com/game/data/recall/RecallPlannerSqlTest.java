package com.game.data.recall;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.audit.proto.TransactionReason;
import com.game.data.ops.OpsException;
import com.game.data.ops.OpsIds;
import com.game.data.ops.pb.AuditReplayLineRow;
import com.game.data.ops.pb.OpsJobEventRow;
import com.game.data.ops.pb.OpsJobEventType;
import com.game.data.ops.pb.OpsJobKind;
import com.game.data.ops.pb.OpsJobPlayerRow;
import com.game.data.ops.pb.OpsJobRow;
import com.game.data.ops.pb.OpsJobStatus;
import com.game.data.ops.pb.RecallSourceRow;
import com.game.data.query.TransactionLogQueryService;
import com.game.data.testing.DataSqlFixture;
import com.game.data.testing.TestIds;
import com.game.data.txlog.TransactionLogRow;
import com.game.data.txlog.TransactionLogSink;
import com.game.player.store.state.BagItemState;
import com.game.player.store.state.BagState;
import com.game.player.store.state.CurrencyState;
import com.game.player.store.state.PlayerState;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/**
 * 回收计划（T-C1，§5.2–§5.4）：金币可作目标、扣减行不算候选、同一 tx 只计一次、已回收与要人工核对的源流水标出且不计入、
 * 按已落盘状态试算可回收量与缺口、截断 422 零变更且照写审计作业、摘要覆盖命中的每一行；参数校验（保留期、全服窗口、players 上限）。
 */
class RecallPlannerSqlTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final Duration MAX_WINDOW = Duration.ofDays(7);

    private DataSqlFixture db;
    private OpsIds ids;

    @BeforeEach
    void setUp() throws Exception {
        db = DataSqlFixture.create();
        ids = TestIds.ready(3);
    }

    @AfterEach
    void tearDown() throws Exception {
        ids.close();
        db.close();
    }

    private RecallPlanner planner(int maxRows) {
        return new RecallPlanner(new TransactionLogQueryService(db.txlog, MAX_WINDOW), db.players, db.jobs(), ids, db.tx(),
                new ObjectMapper(), Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC), maxRows, "test-runner");
    }

    private void txlog(TransactionLogRow... rows) {
        new TransactionLogSink(db.txlog, db.tx(), 50, Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC))
                .insert(List.of(rows));
    }

    private static TransactionLogRow gold(long txId, long timeMs, long from, long to, long delta, int reason) {
        return new TransactionLogRow(txId, timeMs, reason, 1, from, to, 0, delta, 0, 0, 0, 0, 0, 0, "", 1);
    }

    private static TransactionLogRow item(long txId, long timeMs, long to, int config, int qty) {
        return new TransactionLogRow(txId, timeMs, 9, 2, 0, to, 0, 0, 0, 0, 900 + txId, config, qty, 0, "", 1);
    }

    private static RecallPlanner.Filter gold(List<Long> players, List<Integer> reasons) {
        return RecallPlanner.filter(players, "currency", 0L, null, 0L, 1_000L, reasons, NOW, Duration.ZERO, MAX_WINDOW);
    }

    private static RecallPlanner.Filter item(List<Long> players) {
        return RecallPlanner.filter(players, "item", null, 501L, 0L, 1_000L, null, NOW, Duration.ZERO, MAX_WINDOW);
    }

    private Map<String, Object> preview(RecallPlanner.Filter filter) {
        RecallPlanner planner = planner(100);
        return planner.preview(planner.match(filter, "ops", ""), true);
    }

    private String digest(RecallPlanner.Filter filter) {
        return planner(100).match(filter, "ops", "").digest();
    }

    @Test
    void 金币可回收_扣减行不算候选_已回收的标出不计入_按落盘状态估缺口() throws Exception {
        db.insertPlayer(7, 1, 1, 0, 1, true, 0, 1, 1);
        db.putState(7, PlayerState.newBuilder().setCurrency(CurrencyState.newBuilder().addBalances(250)).build()
                .toByteArray(), 1, 1);
        txlog(gold(1, 100, 0, 7, 300, 9), gold(2, 110, 7, 0, -50, 10), gold(3, 120, 0, 7, 100, 9),
                gold(4, 130, 0, 8, 40, 9), gold(5, 140, 0, 7, 20, 25));
        try (Connection c = db.dataSource.getConnection()) {
            db.ops.insert(c, RecallSourceRow.newBuilder().setTxId(3).setJobId(1).setPlayerId(7).build());
        }

        Map<String, Object> out = preview(gold(List.of(7L, 7L), List.of(9)));

        assertThat(list(out, "rows")).extracting(m -> m.get("txId"), m -> m.get("alreadyRecalled"))
                .as("只认获得行；原因过滤 9；同一玩家重复给只查一次").containsExactly(
                        org.assertj.core.groups.Tuple.tuple("1", false), org.assertj.core.groups.Tuple.tuple("3", true));
        assertThat(list(out, "players")).singleElement().satisfies(p -> assertThat(p)
                .containsEntry("player", "7").containsEntry("owed", "300").containsEntry("recoverable", "250")
                .containsEntry("shortfall", "50").doesNotContainKey("note"));
        assertThat(map(out, "totals")).containsEntry("alreadyRecalled", 1).containsEntry("owed", "300")
                .containsEntry("estimatedShortfall", "50");
        assertThat(out).containsEntry("truncated", false).containsEntry("dryRun", true);
        assertThat(db.count("ops_job")).as("不截断时不写作业").isZero();
    }

    @Test
    void 摘要覆盖条件与命中的每一行_多一行少一行要核对的变了都不同() throws Exception {
        txlog(gold(1, 100, 0, 7, 300, 9), gold(2, 110, 0, 8, 40, 9));
        String first = digest(gold(List.of(), null));

        assertThat(first).hasSize(64).isEqualTo(digest(gold(List.of(), List.of()))).as("条件也进摘要")
                .isNotEqualTo(digest(gold(List.of(), List.of(9))));
        txlog(gold(3, 120, 0, 9, 1, 9));
        String withNewRow = digest(gold(List.of(), null));
        assertThat(withNewRow).isNotEqualTo(first);
        try (Connection c = db.dataSource.getConnection()) {
            db.ops.insert(c, RecallSourceRow.newBuilder().setTxId(3).setJobId(1).setPlayerId(9).build());
        }
        assertThat(digest(gold(List.of(), null))).as("收过的行不在计划里").isEqualTo(first);
        try (Connection c = db.dataSource.getConnection()) {
            db.ops.insert(c, AuditReplayLineRow.newBuilder().setFileSha256("f").setLineNo(1).setTxId(2).setOutcome("inserted")
                    .build());
        }
        assertThat(digest(gold(List.of(), null))).isNotEqualTo(first);
    }

    @Test
    void 兜底日志回灌才入库的行只列出来核对_不自动收_入库时已有原行的照收() throws Exception {
        txlog(gold(1, 100, 0, 7, 300, 9), gold(2, 110, 0, 8, 40, 9));
        try (Connection c = db.dataSource.getConnection()) {
            db.ops.insert(c, AuditReplayLineRow.newBuilder().setFileSha256("f").setLineNo(1).setTxId(1).setOutcome("inserted")
                    .build());
            db.ops.insert(c, AuditReplayLineRow.newBuilder().setFileSha256("f").setLineNo(2).setTxId(2).setOutcome("duplicate")
                    .build());
        }

        RecallPlanner.Plan plan = planner(100).match(gold(List.of(), null), "ops", "");

        assertThat(plan.needsReview()).containsExactly(1L);
        assertThat(plan.dues()).containsExactly(
                new RecallPlanner.PlayerDue(8, 40, List.of(new RecallPlanner.Source(2, 110, 0, 40))));
    }

    private void rollback(long jobId, long snapshotMs, long writtenMs, boolean assets, String outcome) {
        db.jobs().insertPlayer(OpsJobPlayerRow.newBuilder().setJobId(jobId).setPlayerId(7).setPlannedSnapshotMs(snapshotMs)
                .setWrittenMs(writtenMs).setRestoresAssets(assets).setOutcome(outcome).build());
    }

    @Test
    void 被回档撤销的获得不再收_那次回档又被撤销就照收_回档还原的数量不算获得() {
        txlog(gold(1, 100, 0, 7, 300, 9), gold(2, 200, 0, 7, 40, 9),
                gold(3, 300, 0, 7, 5, TransactionReason.TX_ROLLBACK_RESTORE_VALUE), gold(4, 400, 0, 7, 20, 9));
        rollback(1, 150, 300, true, "RESTORED");
        rollback(2, 50, 600, false, "RESTORED");
        rollback(3, 50, 700, true, "fence_lost");

        RecallPlanner.Plan plan = planner(100).match(gold(List.of(7L), null), "ops", "");

        assertThat(plan.undone()).as("只有回到 150 的那次动了资产").containsExactly(2L);
        assertThat(plan.dues()).singleElement().satisfies(due -> {
            assertThat(due.amount()).isEqualTo(320);
            assertThat(due.sources()).extracting(RecallPlanner.Source::txId).containsExactly(1L, 4L);
        });
        assertThat(list(preview(gold(List.of(7L), null)), "rows")).extracting(m -> m.get("undoneByRollback"))
                .containsExactly(false, true, false);

        rollback(4, 250, 500, true, "RESTORED");
        assertThat(planner(100).match(gold(List.of(7L), null), "ops", "").undone())
                .as("拿那次回档之前的快照撤销它：200 的获得回来了，400 的没了").containsExactly(4L);
    }

    @Test
    void 全服按物品_走配置号_截断时422零变更并写审计作业() {
        txlog(item(1, 100, 7, 501, 2), item(2, 110, 8, 501, 1), item(3, 120, 9, 501, 4), item(4, 130, 9, 502, 4));

        RecallPlanner exact = planner(3);
        Map<String, Object> out = exact.preview(exact.match(item(List.of()), "ops", "排查"), true);
        assertThat(list(out, "rows")).extracting(m -> m.get("txId")).containsExactly("1", "2", "3");
        assertThat(list(out, "players")).extracting(m -> m.get("note")).as("玩家不存在，算不出能收多少")
                .containsOnly("player_not_found");

        assertThatThrownBy(() -> planner(2).match(item(List.of()), "ops", "排查")).isInstanceOfSatisfying(OpsException.class, e -> {
            assertThat(e.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
            assertThat(e.code()).isEqualTo(OpsException.RESULT_TRUNCATED);
            assertThat(e.details()).containsEntry("truncated", true).containsEntry("audited", true).containsKey("jobId");
        });
        OpsJobRow job = db.jobs().findByIdemKey(
                "auto:" + db.jdbc().queryForObject("SELECT job_id FROM ops_job", Long.class)).orElseThrow();
        assertThat(job.getKind()).isEqualTo(OpsJobKind.OPS_JOB_RECALL);
        assertThat(job.getStatus()).isEqualTo(OpsJobStatus.OPS_JOB_REJECTED);
        assertThat(job.getResultCode()).isEqualTo(OpsException.RESULT_TRUNCATED);
        assertThat(job.getReason()).isEqualTo("排查");
        assertThat(db.jobs().events(job.getJobId())).extracting(OpsJobEventRow::getType)
                .containsExactly(OpsJobEventType.OPS_JOB_EVENT_RESULT);
    }

    @Test
    void 指定玩家时按玩家走获得方索引_物品数量按堆叠估() {
        db.insertPlayer(9, 1, 1, 0, 1, true, 0, 1, 1);
        db.putState(9, PlayerState.newBuilder().setBag(BagState.newBuilder()
                .addItems(BagItemState.newBuilder().setItemUuid(1).setConfigId(501).setStackSize(3).setBagType(0))
                .addItems(BagItemState.newBuilder().setItemUuid(2).setConfigId(501).setStackSize(2).setBagType(1))
                .addItems(BagItemState.newBuilder().setItemUuid(3).setConfigId(777).setStackSize(9))).build()
                .toByteArray(), 1, 1);
        txlog(item(1, 100, 7, 501, 2), item(3, 120, 9, 501, 4), item(5, 140, 9, 501, 4));

        Map<String, Object> out = preview(item(List.of(9L)));

        assertThat(list(out, "rows")).extracting(m -> m.get("txId")).containsExactly("3", "5");
        assertThat(list(out, "players")).singleElement().satisfies(p -> assertThat(p).containsEntry("owed", "8")
                .containsEntry("recoverable", "5").containsEntry("shortfall", "3"));
    }

    private static void refused(String why, List<Long> players, String kind, Long currencyType, Long itemConfigId, long since,
                                long until, Duration retention) {
        assertThatThrownBy(() -> RecallPlanner.filter(players, kind, currencyType, itemConfigId, since, until, null, NOW,
                retention, MAX_WINDOW)).as(why).isInstanceOfSatisfying(OpsException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    void 参数校验() {
        refused("货币必须给币种", List.of(), "currency", null, null, 0, 1, Duration.ZERO);
        refused("没有这种货币", List.of(), "currency", 4L, null, 0, 1, Duration.ZERO);
        refused("币种越过 uint32", List.of(), "currency", 1L << 32, null, 0, 1, Duration.ZERO);
        refused("物品配置号不能为 0", List.of(), "item", null, 0L, 0, 1, Duration.ZERO);
        refused("全服窗口超上限", List.of(), "currency", 0L, null, 0, MAX_WINDOW.toMillis() + 1, Duration.ZERO);
        refused("全服窗口宽度溢出也算超上限", List.of(), "currency", 0L, null, Long.MIN_VALUE, Long.MAX_VALUE, Duration.ZERO);
        refused("早于流水保留期", List.of(1L), "currency", 0L, null, NOW - Duration.ofDays(31).toMillis(), NOW,
                Duration.ofDays(30));
        refused("空窗口", List.of(1L), "currency", 0L, null, 5, 5, Duration.ZERO);
        assertThat(RecallPlanner.filter(List.of(1L), "currency", 0L, null, 0L, Long.MAX_VALUE, null, NOW, Duration.ZERO,
                MAX_WINDOW).players()).as("指定玩家时不限窗口").containsExactly(1L);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, Object> m, String key) {
        return (Map<String, Object>) m.get(key);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Map<String, Object> m, String key) {
        return (List<Map<String, Object>>) m.get(key);
    }
}
