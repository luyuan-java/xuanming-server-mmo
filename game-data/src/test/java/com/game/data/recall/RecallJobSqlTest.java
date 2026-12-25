package com.game.data.recall;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.audit.proto.TransactionReason;
import com.game.data.DataProperties;
import com.game.data.metrics.DataMetrics;
import com.game.data.ops.OpsException;
import com.game.data.ops.OpsIds;
import com.game.data.ops.OpsJobRunner;
import com.game.data.ops.OpsJobService;
import com.game.data.ops.OpsJobStore;
import com.game.data.ops.fence.AdminOwnership;
import com.game.data.ops.pb.OpsJobPlayerRow;
import com.game.data.ops.pb.OpsJobRow;
import com.game.data.ops.pb.OpsJobStatus;
import com.game.data.query.TransactionLogQueryService;
import com.game.data.rollback.BattleLockGate;
import com.game.data.snapshot.SnapshotCauses;
import com.game.data.store.PlayerSnapshotEntry;
import com.game.data.testing.DataSqlFixture;
import com.game.data.testing.TestIds;
import com.game.data.txlog.TransactionLogRow;
import com.game.data.txlog.TransactionLogSink;
import com.game.player.store.OwnerState;
import com.game.player.store.PlayerStore;
import com.game.player.store.state.BagItemState;
import com.game.player.store.state.BagState;
import com.game.player.store.state.CurrencyDebtState;
import com.game.player.store.state.CurrencyState;
import com.game.player.store.state.PlayerState;
import com.game.table.ConfigTables;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 批量回收从受理到写回：生产的作业框架、归属栅栏与写事务 + H2（或 {@code -Dgame.it.mysql} 的真 MySQL）；
 * 让出请求、位置墓碑、战斗锁与落库完整性闸是替身。
 */
class RecallJobSqlTest {

    private static final ConfigTables TABLES = ConfigTables.load(Path.of("../config-data/tables"));
    /** 物品表里最大堆叠 1 与 9999 的各一种。 */
    private static final int UNIQUE_ITEM = 1;
    private static final int STACKABLE_ITEM = 3001;

    private final long base = System.currentTimeMillis() - Duration.ofHours(2).toMillis();
    private final ObjectMapper json = new ObjectMapper();
    private final Set<Long> inBattle = ConcurrentHashMap.newKeySet();
    private final IngestCompleteness ingest = mock(IngestCompleteness.class);
    /** 写事务真提交之后再抛异常的次数：模拟提交确认丢失。 */
    private final AtomicInteger lostCommitAcks = new AtomicInteger();
    /** 非 null 时在查战斗锁那一刻先跑它。 */
    private volatile Runnable beforeWrites;

    private DataSqlFixture db;
    private OpsIds ids;
    private OpsJobStore jobs;
    private ScheduledExecutorService fence;
    private final List<OpsJobRunner> runners = new ArrayList<>();
    private RecallService service;

    @BeforeEach
    void setUp() throws Exception {
        db = DataSqlFixture.create();
        ids = TestIds.ready(31);
        jobs = db.jobs();
        fence = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("test-ops-fence").daemon(true).factory());
        when(ingest.check(anyLong())).thenReturn(new IngestCompleteness.Verdict(null, Map.of()));
        service = service(Map.of("game.data.ops.enabled", "true", "game.data.ops.claim-wait", "2s"));
    }

    @AfterEach
    void tearDown() throws Exception {
        runners.forEach(OpsJobRunner::stop);
        fence.shutdownNow();
        ids.close();
        db.close();
    }

    private RecallService service(Map<String, String> settings) {
        DataProperties props = new Binder(new MapConfigurationPropertySource(settings))
                .bindOrCreate("game.data", DataProperties.class);
        Clock clock = Clock.systemUTC();
        DataMetrics metrics = new DataMetrics(new SimpleMeterRegistry());
        OpsJobRunner runner = new OpsJobRunner(jobs, db.tx(), json, metrics, clock, "test-runner", props.ops().heartbeat(),
                props.ops().staleAfter(), props.ops().jobTimeout(), fence);
        runners.add(runner);
        PlayerStore store = db.playerStore(System::currentTimeMillis);
        AdminOwnership ownership = new AdminOwnership(store, db.tx(),
                (player, epoch) -> db.playerMapper.releaseOwner(player, epoch, System.currentTimeMillis()),
                (player, epoch) -> CompletableFuture.completedFuture(true), metrics);
        BattleLockGate battleLocks = new BattleLockGate(players -> {
            if (beforeWrites != null) {
                beforeWrites.run();
            }
            return CompletableFuture.completedFuture(players.stream()
                    .collect(Collectors.toMap(Function.identity(), inBattle::contains)));
        }, Duration.ofSeconds(5));
        RecallWriter writer = new RecallWriter(store, db.playerMapper, db.players, db.snapshots, db.txlog, jobs, ids,
                new TransactionTemplate(losingCommitAcks(db.transactionManager)), json, clock);
        RecallPlanner planner = new RecallPlanner(new TransactionLogQueryService(db.txlog, Duration.ofDays(7)), db.players,
                jobs, ids, db.tx(), json, clock, 100, "test-runner");
        return new RecallService(planner, ingest, TABLES,
                new RecallJob.Deps(writer, ownership, battleLocks, jobs, metrics, json, props.ops().claimWait()),
                new OpsJobService(jobs, ids, runner, db.tx(), json, clock), props, clock);
    }

    private PlatformTransactionManager losingCommitAcks(PlatformTransactionManager real) {
        return new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return real.getTransaction(definition);
            }

            @Override
            public void commit(TransactionStatus status) {
                real.commit(status);
                if (lostCommitAcks.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                    throw new TransactionSystemException("commit acknowledgement lost");
                }
            }

            @Override
            public void rollback(TransactionStatus status) {
                real.rollback(status);
            }
        };
    }

    // ------------------------------------------------------------------ 造数据

    private void player(long playerId, boolean online, PlayerState state) {
        long now = System.currentTimeMillis();
        db.insertPlayer(playerId, 1, 9, 1001, 4, !online, online ? now + 3_600_000 : 0, base, base);
        db.putState(playerId, state.toByteArray(), 4, base);
    }

    private static PlayerState gold(long amount) {
        return PlayerState.newBuilder().setSpectateChatPref(2).setCurrency(CurrencyState.newBuilder().addBalances(amount)).build();
    }

    private static PlayerState bag(BagItemState... items) {
        return PlayerState.newBuilder().setBag(BagState.newBuilder().addAllItems(List.of(items))).build();
    }

    private static BagItemState item(long uuid, int configId, int size) {
        return BagItemState.newBuilder().setItemUuid(uuid).setConfigId(configId).setStackSize(size).build();
    }

    private void granted(TransactionLogRow... rows) {
        new TransactionLogSink(db.txlog, db.tx(), 50, Clock.systemUTC()).insert(List.of(rows));
    }

    private TransactionLogRow goldGrant(long txId, long playerId, long delta) {
        return new TransactionLogRow(txId, base + txId, 9, 1, 0, playerId, 0, delta, 0, 0, 0, 0, 0, 55, "", 1);
    }

    private TransactionLogRow itemGrant(long txId, long playerId, long uuid, int configId, int quantity) {
        return new TransactionLogRow(txId, base + txId, 9, 2, 0, playerId, 0, 0, 0, 0, uuid, configId, quantity, 55, "", 1);
    }

    // ------------------------------------------------------------------ 请求与读回

    private RecallService.Body body(Long currencyType, Long itemConfigId, String ifOnline, String shortfall, String digest) {
        return new RecallService.Body(null, currencyType != null ? "currency" : "item", currencyType, itemConfigId, base,
                base + 60_000, List.of(9), ifOnline, shortfall, "误发回收", digest == null, digest, null);
    }

    private String digest(Long currencyType, Long itemConfigId) {
        return (String) service.handle(body(currencyType, itemConfigId, null, null, null), "ops", null).get("planDigest");
    }

    /** 先预览再执行，等作业终结。 */
    private OpsJobRow recall(Long currencyType, Long itemConfigId, String ifOnline, String shortfall, String key)
            throws Exception {
        Map<String, Object> accepted = service.handle(
                body(currencyType, itemConfigId, ifOnline, shortfall, digest(currencyType, itemConfigId)), "ops", key);
        return await(Long.parseUnsignedLong((String) accepted.get("jobId")));
    }

    private OpsJobRow await(long jobId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            OpsJobRow job = jobs.findJob(jobId).orElseThrow();
            if (job.getFinishedMs() != 0 && jobs.active().isEmpty()) {
                return job;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("recall job did not finish: " + jobs.findJob(jobId));
    }

    private Map<Long, String> outcomes(OpsJobRow job) {
        return jobs.players(job.getJobId(), 0, 100).stream().collect(Collectors.toMap(OpsJobPlayerRow::getPlayerId,
                OpsJobPlayerRow::getOutcome, (a, b) -> a, TreeMap::new));
    }

    private PlayerState persisted(long playerId) throws Exception {
        return PlayerState.parseFrom(db.players.find(playerId).stateBytes());
    }

    private OwnerState owner(long playerId) {
        return db.tx().execute(status -> db.playerMapper.selectOwnerForUpdate(playerId));
    }

    private JsonNode summary(OpsJobRow job) throws Exception {
        return json.readTree(job.getSummaryJson());
    }

    private List<Map<String, Object>> recallFlows() {
        return db.jdbc().queryForList("SELECT from_player, currency_delta, balance_before, balance_after, item_uuid, "
                        + "item_quantity, correlation_id FROM transaction_log WHERE reason = ? ORDER BY from_player, item_uuid",
                TransactionReason.TX_BATCH_RECALL_VALUE);
    }

    private Map<Long, Long> recoveredBySource() {
        return db.jdbc().query("SELECT tx_id, recovered_qty FROM recall_source", rs -> {
            Map<Long, Long> out = new TreeMap<>();
            while (rs.next()) {
                out.put(rs.getLong(1), rs.getLong(2));
            }
            return out;
        });
    }

    // ------------------------------------------------------------------ 用例

    @Test
    void 货币不够扣_差额挂欠款_快照存档流水与用掉的源流水都写下_归属放回_再收就是空计划() throws Exception {
        player(7, false, gold(120));
        granted(goldGrant(101, 7, 100), goldGrant(102, 7, 50), goldGrant(103, 7, 40));

        OpsJobRow job = recall(0L, null, null, "debt", "k1");

        assertThat(job.getStatus()).isEqualTo(OpsJobStatus.OPS_JOB_SUCCEEDED);
        assertThat(job.getResultCode()).isEqualTo("ok");
        assertThat(outcomes(job)).isEqualTo(Map.of(7L, "RECALLED"));
        assertThat(summary(job).get("taken").asText()).isEqualTo("120");
        assertThat(summary(job).get("debt").asText()).isEqualTo("70");
        String jobId = Long.toUnsignedString(job.getJobId());
        PlayerState after = persisted(7);
        assertThat(after.getSpectateChatPref()).as("别的内容原样").isEqualTo(2);
        assertThat(after.getCurrency().getBalancesList()).containsExactly(0L);
        CurrencyDebtState debt = after.getCurrency().getDebts(0);
        assertThat(debt.getOwed()).isEqualTo(70);
        assertThat(debt.getGmOperator()).isEqualTo("ops");
        assertThat(debt.getReason()).isEqualTo("gm_recall op=" + jobId);
        assertThat(recallFlows()).singleElement().satisfies(flow -> {
            assertThat(((Number) flow.get("from_player")).longValue()).isEqualTo(7);
            assertThat(((Number) flow.get("currency_delta")).longValue()).isEqualTo(-120);
            assertThat(((Number) flow.get("balance_before")).longValue()).isEqualTo(120);
            assertThat(((Number) flow.get("balance_after")).longValue()).isZero();
            assertThat(((Number) flow.get("correlation_id")).longValue()).isEqualTo(job.getJobId());
        });
        assertThat(recoveredBySource()).isEqualTo(Map.of(101L, 100L, 102L, 20L, 103L, 0L));
        PlayerSnapshotEntry before = db.snapshots.findById(jobs.players(job.getJobId(), 0, 1).getFirst().getPreSnapshotId());
        assertThat(before.getCause()).isEqualTo(SnapshotCauses.PRE_GM_EDIT);
        assertThat(before.getOperator()).isEqualTo("ops");
        assertThat(PlayerState.parseFrom(before.getPlayerState())).isEqualTo(gold(120));
        assertThat(owner(7).released()).isTrue();

        String empty = digest(0L, null);
        assertThatThrownBy(() -> service.handle(body(0L, null, null, "debt", empty), "ops", "k2"))
                .isInstanceOfSatisfying(OpsException.class, e -> {
                    assertThat(e.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(e.code()).isEqualTo(OpsException.EMPTY_RECALL_PLAN);
                    assertThat(e.details()).containsEntry("errorCode", 37);
                });
    }

    @Test
    void 不可叠加的只收流水点名的实例_可叠加的按数量收_收不够如实报告() throws Exception {
        player(7, false, bag(item(8001, UNIQUE_ITEM, 1), item(8002, UNIQUE_ITEM, 1), item(8003, STACKABLE_ITEM, 30)));
        granted(itemGrant(201, 7, 8001, UNIQUE_ITEM, 1), itemGrant(202, 7, 8099, UNIQUE_ITEM, 1),
                itemGrant(203, 7, 7777, STACKABLE_ITEM, 25));

        OpsJobRow unique = recall(null, (long) UNIQUE_ITEM, null, null, "k1");

        assertThat(unique.getStatus()).isEqualTo(OpsJobStatus.OPS_JOB_PARTIAL);
        assertThat(unique.getResultCode()).isEqualTo("recall_incomplete");
        assertThat(outcomes(unique)).isEqualTo(Map.of(7L, "SHORTFALL"));
        assertThat(summary(unique).get("shortfall").asText()).isEqualTo("1");
        assertThat(persisted(7).getBag().getItemsList()).extracting(BagItemState::getItemUuid).containsExactly(8002L, 8003L);
        assertThat(recoveredBySource()).as("没收到的那一行也用掉了").isEqualTo(Map.of(201L, 1L, 202L, 0L));

        OpsJobRow stack = recall(null, (long) STACKABLE_ITEM, null, null, "k2");

        assertThat(stack.getStatus()).isEqualTo(OpsJobStatus.OPS_JOB_SUCCEEDED);
        assertThat(persisted(7).getBag().getItems(1).getStackSize()).isEqualTo(5);
        assertThat(recallFlows()).extracting(flow -> ((Number) flow.get("item_quantity")).intValue()).containsExactly(1, 25);
    }

    @Test
    void 在线的缺省不动_kick先请下线再收_战斗中的不动_没动过的源流水留着下次收() throws Exception {
        player(7, true, gold(100));
        player(8, false, gold(100));
        inBattle.add(8L);
        granted(goldGrant(101, 7, 10), goldGrant(102, 8, 10), goldGrant(103, 9, 10));

        OpsJobRow rejected = recall(0L, null, "reject", null, "k1");

        assertThat(rejected.getStatus()).isEqualTo(OpsJobStatus.OPS_JOB_REJECTED);
        assertThat(outcomes(rejected)).isEqualTo(Map.of(7L, "player_online", 8L, "in_battle", 9L, "player_not_found"));
        assertThat(summary(rejected).get("notProcessed").asText()).isEqualTo("30");
        assertThat(recoveredBySource()).isEmpty();
        assertThat(persisted(8)).isEqualTo(gold(100));
        assertThat(db.count("player_snapshot")).isZero();
        assertThat(owner(8).released()).as("占过的归属放回").isTrue();

        inBattle.clear();
        OpsJobRow kicked = recall(0L, null, "kick", null, "k2");

        assertThat(kicked.getStatus()).isEqualTo(OpsJobStatus.OPS_JOB_PARTIAL);
        assertThat(outcomes(kicked)).isEqualTo(Map.of(7L, "RECALLED", 8L, "RECALLED", 9L, "player_not_found"));
        assertThat(persisted(7).getCurrency().getBalances(0)).isEqualTo(90);
        assertThat(recoveredBySource()).isEqualTo(Map.of(101L, 10L, 102L, 10L));
    }

    @Test
    void 计划定下之后又被回档撤销_这名玩家不动() throws Exception {
        player(7, false, gold(100));
        granted(goldGrant(101, 7, 10));
        beforeWrites = () -> jobs.insertPlayer(OpsJobPlayerRow.newBuilder().setJobId(1).setPlayerId(7).setPlannedSnapshotMs(base)
                .setWrittenMs(System.currentTimeMillis()).setRestoresAssets(true).setOutcome("RESTORED").build());

        OpsJobRow job = recall(0L, null, null, null, "k1");

        assertThat(outcomes(job)).isEqualTo(Map.of(7L, "plan_changed"));
        assertThat(persisted(7)).isEqualTo(gold(100));
        assertThat(recoveredBySource()).isEmpty();
    }

    @Test
    void 写到一半取消_没轮到的不写_归属放回() throws Exception {
        player(7, false, gold(100));
        granted(goldGrant(101, 7, 10));
        beforeWrites = () -> {
            jobs.requestCancel(jobs.active().orElseThrow().getJobId());
            try {
                Thread.sleep(1_100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        OpsJobRow job = recall(0L, null, null, null, "k1");

        assertThat(job.getStatus()).isEqualTo(OpsJobStatus.OPS_JOB_CANCELLED);
        assertThat(outcomes(job)).isEqualTo(Map.of(7L, "cancelled"));
        assertThat(persisted(7)).isEqualTo(gold(100));
        assertThat(recoveredBySource()).isEmpty();
        assertThat(owner(7).released()).isTrue();
    }

    @Test
    void 提交确认丢失_以库里已提交的结局为准_不重复扣() throws Exception {
        player(7, false, gold(100));
        granted(goldGrant(101, 7, 10));
        lostCommitAcks.set(1);

        OpsJobRow job = recall(0L, null, null, null, "k1");

        assertThat(job.getStatus()).isEqualTo(OpsJobStatus.OPS_JOB_SUCCEEDED);
        assertThat(outcomes(job)).isEqualTo(Map.of(7L, "RECALLED"));
        assertThat(persisted(7).getCurrency().getBalances(0)).isEqualTo(90);
        assertThat(recallFlows()).hasSize(1);
    }

    @Test
    void 执行的门槛_写开关_摘要_幂等键_落库完整_预览之后变了要重看() throws Exception {
        player(7, false, gold(100));
        granted(goldGrant(101, 7, 10));
        String digest = digest(0L, null);

        assertThatThrownBy(() -> service(Map.of()).handle(body(0L, null, null, null, digest), "ops", "k1"))
                .isInstanceOfSatisfying(OpsException.class, e -> assertThat(e.code()).isEqualTo(OpsException.OPS_DISABLED));
        assertThatThrownBy(() -> service.handle(body(0L, null, null, null, " "), "ops", "k1"))
                .isInstanceOfSatisfying(OpsException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> service.handle(body(0L, null, null, null, digest), "ops", null))
                .isInstanceOfSatisfying(OpsException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> service.handle(body(null, (long) UNIQUE_ITEM, null, "debt", digest), "ops", "k1"))
                .as("物品没有欠款").isInstanceOfSatisfying(OpsException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> service.handle(body(null, 999_999_999L, null, null, null), "ops", null))
                .as("配表里没有").isInstanceOfSatisfying(OpsException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST));

        when(ingest.check(anyLong())).thenReturn(new IngestCompleteness.Verdict("outbox_pending", Map.of()));
        assertThatThrownBy(() -> service.handle(body(0L, null, null, null, digest), "ops", "k1"))
                .isInstanceOfSatisfying(OpsException.class, e -> assertThat(e.code()).isEqualTo(OpsException.INGEST_LAGGING));
        assertThat(service.handle(body(0L, null, null, null, null), "ops", null)).as("预览照给，并说明不完整")
                .containsEntry("ingestComplete", false).containsEntry("ingestReason", "outbox_pending");
        when(ingest.check(anyLong())).thenReturn(new IngestCompleteness.Verdict(null, Map.of()));

        granted(goldGrant(102, 7, 5));
        assertThatThrownBy(() -> service.handle(body(0L, null, null, null, digest), "ops", "k1"))
                .isInstanceOfSatisfying(OpsException.class, e -> {
                    assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.code()).isEqualTo(OpsException.PLAN_DIGEST_MISMATCH);
                    assertThat(e.details()).containsEntry("planDigest", digest(0L, null));
                });
        assertThat(db.count("ops_job")).as("没过门槛的都没立作业").isZero();

        RecallService.Body latest = body(0L, null, null, null, digest(0L, null));
        Map<String, Object> accepted = service.handle(latest, "ops", "k1");
        await(Long.parseUnsignedLong((String) accepted.get("jobId")));
        assertThat(service.handle(latest, "ops", "k1")).as("同一个键重发拿回原作业")
                .containsEntry("replayed", true).containsEntry("jobId", accepted.get("jobId"));
        assertThat(persisted(7).getCurrency().getBalances(0)).isEqualTo(85);
    }
}
