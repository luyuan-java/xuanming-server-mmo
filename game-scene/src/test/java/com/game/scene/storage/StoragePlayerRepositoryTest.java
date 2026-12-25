package com.game.scene.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.game.audit.proto.TransactionLogRecord;
import com.game.player.store.OwnerState;
import com.game.player.store.PlayerRow;
import com.game.player.store.PlayerStore;
import com.game.player.store.PlayerStore.HandOffMode;
import com.game.player.store.PlayerStore.HandOffResult;
import com.game.player.store.PlayerStore.FinalSaveReceipt;
import com.game.player.store.PlayerStore.FinalSaveStatus;
import com.game.player.store.audit.AuditOutboxEntry;
import com.game.player.store.state.Facing;
import com.game.player.store.state.PlayerState;
import com.game.proto.common.base.RoleAdmissionIdentity;
import com.game.scene.audit.SaveAudit;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.world.PlayerData;
import com.game.scene.world.PlayerRepository.HandOffAttempts;
import com.game.scene.world.PlayerRepository.HandOffOutcome;
import com.game.scene.world.PlayerRepository.FinalSaveRegistration;
import com.game.scene.world.PlayerRepository.LoadResult;
import com.game.scene.world.PlayerRepository.ProbeOutcome;
import com.game.scene.world.PlayerRepository.ProgressResult;
import com.game.scene.world.PlayerSave;
import com.game.scene.world.Vec3;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;

class StoragePlayerRepositoryTest {

    private final PlayerStore store = mock(PlayerStore.class);
    /** 记录投递到「逻辑线程」的任务，由测试手动执行，验证回调不在 load 调用栈内。 */
    private final List<Runnable> logicTasks = new ArrayList<>();
    private final Executor logic = logicTasks::add;
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final SceneMetrics metrics = new SceneMetrics(meters);

    @Test void 疏散水位在队列达到一半时关闭_恢复后开启_停池永不再接() {
        var queue = new java.util.concurrent.LinkedBlockingQueue<Runnable>(4);
        var pool = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, queue);
        try {
            var repository = new StoragePlayerRepository(store, pool, logic, metrics);
            assertThat(repository.evacuationCapacityAvailable()).isTrue();
            queue.add(() -> { });
            assertThat(repository.evacuationCapacityAvailable()).isTrue();
            queue.add(() -> { });
            assertThat(repository.evacuationCapacityAvailable()).isFalse();
            queue.remove();
            assertThat(repository.evacuationCapacityAvailable()).isTrue();
            pool.shutdown();
            assertThat(repository.evacuationCapacityAvailable()).isFalse();
        } finally {
            pool.shutdownNow();
        }
    }

    private RoleAdmissionIdentity original() {
        return RoleAdmissionIdentity.newBuilder().setPlayerId(1001).setOwnerEpoch(6).setOwnerRevision(3)
                .setGeneration(6).setLoginGeneration(5).setSceneNodeId("9").setSceneInstanceId("scene-original")
                .setSceneId(23).setZoneId(1).setSessionId(11).build();
    }

    @Test
    void 生产加载原字节原账号传新准入_拒绝时不降级裸E加载() {
        var admission = original();
        PlayerRow row = new PlayerRow(); row.setPlayerId(1001); row.setOwnerEpoch(6);
        when(store.loadForScene(eq(admission), eq(" 原账号 "), any()))
                .thenReturn(Optional.of(new PlayerStore.SceneLoad(row, PlayerState.getDefaultInstance())), Optional.empty());
        var repository = new StoragePlayerRepository(store, new DirectExecutorService(), logic, metrics,
                HandOffSettings.DEFAULT, "scene-original");
        List<LoadResult> results = new ArrayList<>();
        repository.load(admission, " 原账号 ", results::add);
        assertThat(results).isEmpty();
        logicTasks.removeFirst().run();
        assertThat(results).singleElement().isInstanceOf(LoadResult.Found.class);
        repository.load(admission, " 原账号 ", results::add);
        logicTasks.removeFirst().run();
        assertThat(results.getLast()).isInstanceOf(LoadResult.NotFound.class);
        verify(store, times(2)).loadForScene(eq(admission), eq(" 原账号 "), any());
        verify(store, never()).loadForScene(anyLong(), anyLong(), anyString(), any());
    }

    @Test
    void 不同source在存储调用前拒绝_原准入放弃不降级裸E() {
        var repository = new StoragePlayerRepository(store, new DirectExecutorService(), logic, metrics,
                HandOffSettings.DEFAULT, "scene-original");
        var admission = original();
        assertThatThrownBy(() -> repository.load(admission.toBuilder().setSceneInstanceId("another-scene").build(),
                " 原账号 ", ignored -> {})).isInstanceOf(SecurityException.class);
        when(store.releaseSceneAdmission(eq(admission), eq(" 原账号 "), any())).thenReturn(true);
        repository.release(admission, " 原账号 ");
        verify(store).releaseSceneAdmission(eq(admission), eq(" 原账号 "), any());
        verify(store, never()).releaseOwnership(anyLong(), anyLong());
        verify(store, never()).loadForScene(any(RoleAdmissionIdentity.class), anyString(), any());
    }

    @Test
    void 等级列超出int的无符号值饱和到int上限() {
        PlayerRow row = new PlayerRow();
        row.setPlayerId(1001);
        row.setLevel(4_294_967_295L);

        assertThat(StoragePlayerRepository.toData(row, null).level()).isEqualTo(Integer.MAX_VALUE);
        row.setLevel(30);
        assertThat(StoragePlayerRepository.toData(row, null).level()).isEqualTo(30);
    }

    @Test
    void 加载命中_映射成PlayerData并投递回逻辑线程() {
        PlayerRow row = new PlayerRow();
        row.setPlayerId(1001);
        row.setOwnerEpoch(6);
        row.setClassId(3);
        row.setGender(1);
        row.setAppearanceId("look");
        row.setLevel(4);
        row.setSceneConfigId(1);
        row.setPosX(1.5);
        row.setPosY(2.5);
        row.setPosZ(3.5);
        when(store.loadForScene(eq(1001L), eq(6L), anyString(), any()))
                .thenReturn(Optional.of(new PlayerStore.SceneLoad(row, PlayerState.getDefaultInstance())));
        StoragePlayerRepository repository =
                new StoragePlayerRepository(store, new DirectExecutorService(), logic, metrics);
        List<LoadResult> results = new ArrayList<>();

        repository.load(1001, 6, results::add);

        assertThat(results).isEmpty();
        logicTasks.forEach(Runnable::run);
        assertThat(results).containsExactly(new LoadResult.Found(
                new PlayerData(1001, 6, 3, 1, "look", 4, 1, new Vec3(1.5, 2.5, 3.5))));
        verify(store).loadForScene(eq(1001L), eq(6L), anyString(), any());
        verify(store, never()).findPlayer(anyLong());
        verify(store, never()).loadState(anyLong());
    }

    @Test
    void 加载带上持久化数据() {
        PlayerRow row = new PlayerRow();
        row.setPlayerId(1001);
        row.setOwnerEpoch(6);
        PlayerState state = PlayerState.newBuilder().setFacing(Facing.newBuilder().setZ(90)).build();
        when(store.loadForScene(eq(1001L), eq(6L), anyString(), any()))
                .thenReturn(Optional.of(new PlayerStore.SceneLoad(row, state)));
        StoragePlayerRepository repository =
                new StoragePlayerRepository(store, new DirectExecutorService(), logic, metrics);
        List<LoadResult> results = new ArrayList<>();

        repository.load(1001, 6, results::add);
        logicTasks.forEach(Runnable::run);

        assertThat(results).singleElement().isInstanceOfSatisfying(LoadResult.Found.class,
                found -> assertThat(found.data().state()).isEqualTo(state));
    }

    /**
     * 回合制战斗用到的两样东西随加载读出（scene-battle-spec §13.3）：角色名（战斗快照的 {@code name}，取自 player 行；缺了按空串）
     * 与结算账本（{@code player_state.battle_ledger}，库里这份就是落库快照，进场即判 durable）。
     */
    @Test
    void 加载带上角色名与战斗结算账本_没有名字按空串() {
        PlayerRow row = new PlayerRow();
        row.setPlayerId(1001);
        row.setOwnerEpoch(6);
        row.setName("回合制玩家");
        PlayerState state = PlayerState.newBuilder().setBattleLedger(com.game.player.store.state.BattleLedgerState.newBuilder()
                .addApplied(com.game.player.store.state.BattleLedgerEntry.newBuilder().setBattleId(7).setAppliedAtMs(1_700_000_000_007L))
                .addApplied(com.game.player.store.state.BattleLedgerEntry.newBuilder().setBattleId(0x8000_0000_0000_0001L)
                        .setAppliedAtMs(1_700_000_000_008L))).build();
        when(store.loadForScene(eq(1001L), eq(6L), anyString(), any()))
                .thenReturn(Optional.of(new PlayerStore.SceneLoad(row, state)));
        StoragePlayerRepository repository =
                new StoragePlayerRepository(store, new DirectExecutorService(), logic, metrics);
        List<LoadResult> results = new ArrayList<>();

        repository.load(1001, 6, results::add);
        logicTasks.forEach(Runnable::run);

        assertThat(results).singleElement().isInstanceOfSatisfying(LoadResult.Found.class, found -> {
            assertThat(found.data().name()).isEqualTo("回合制玩家");
            assertThat(found.data().state().getBattleLedger()).isEqualTo(state.getBattleLedger());
        });
        row.setName(null);
        assertThat(StoragePlayerRepository.toData(row, null).name()).as("库里没有名字（旧数据）不让加载失败").isEmpty();
    }

    @Test
    void 玩法数据损坏按加载失败处理() {
        PlayerRow row = new PlayerRow();
        row.setPlayerId(1001);
        row.setOwnerEpoch(6);
        when(store.loadForScene(eq(1001L), eq(6L), anyString(), any()))
                .thenThrow(new IllegalStateException("player_state 解析失败"));
        StoragePlayerRepository repository =
                new StoragePlayerRepository(store, new DirectExecutorService(), logic, metrics);
        List<LoadResult> results = new ArrayList<>();

        repository.load(1001, 6, results::add);
        logicTasks.forEach(Runnable::run);

        assertThat(results).singleElement().isInstanceOf(LoadResult.Failed.class);
    }

    @Test
    void 在线存盘_不释放_结局投递回逻辑线程() {
        PlayerState state = PlayerState.newBuilder().setFacing(Facing.newBuilder().setX(1)).build();
        when(store.saveStateHeld(any(), any(), any())).thenReturn(true, false);
        StoragePlayerRepository repository =
                new StoragePlayerRepository(store, new DirectExecutorService(), logic, metrics);
        List<ProgressResult> results = new ArrayList<>();

        repository.saveProgress(new PlayerSave(1001, 9, 4, 2, new Vec3(7, 8, 9), state), SaveAudit.NONE, results::add);
        repository.saveProgress(new PlayerSave(1001, 9, 4, 2, new Vec3(7, 8, 9), state), SaveAudit.NONE, results::add);

        assertThat(results).as("回调不在调用栈内").isEmpty();
        logicTasks.forEach(Runnable::run);
        assertThat(results).containsExactly(ProgressResult.SAVED, ProgressResult.FENCED);
        verify(store, times(2)).saveStateHeld(any(), eq(state), eq(List.of()));
        verify(store, org.mockito.Mockito.never()).saveStateAndRelease(any(), any());
        assertThat(writes("progress", "saved").count()).isEqualTo(1);
        assertThat(writes("progress", "fenced").count()).isEqualTo(1);
    }

    @Test
    void 审计记录与存档交给同一次存储调用_在线存盘_最终登记_交出都带() {
        when(store.saveStateHeld(any(), any(), any())).thenReturn(true);
        when(store.registerFinalSave(any(), any(), any(), anyString(), any())).thenReturn(finalReceipt(FinalSaveStatus.APPLIED));
        when(attemptHandOff()).thenReturn(new HandOffResult.HandedOff(10));
        StoragePlayerRepository repository =
                new StoragePlayerRepository(store, new DirectExecutorService(), logic, metrics);
        SaveAudit audit = new SaveAudit(1, 0,
                List.of(TransactionLogRecord.newBuilder().setTxId(77).setToPlayer(1001).build()), List.of());

        repository.saveProgress(FROZEN, audit, result -> { });
        repository.saveFinal(FROZEN, audit, result -> { });
        repository.handOff(FROZEN, audit, HandOffMode.HOLD, outcome -> { });

        verify(store).saveStateHeld(any(), any(), argThat(StoragePlayerRepositoryTest::carriesRecord77));
        verify(store).registerFinalSave(any(), any(), argThat(StoragePlayerRepositoryTest::carriesRecord77), anyString(), any());
        verify(store).handOffOwnership(any(), any(), argThat(StoragePlayerRepositoryTest::carriesRecord77), anyLong(), anyLong(),
                any(), any());
    }

    private static boolean carriesRecord77(List<AuditOutboxEntry> entries) {
        return entries.size() == 1 && entries.get(0).recordId() == 77 && entries.get(0).playerId() == 1001;
    }

    @Test
    void 在线存盘被线程池拒绝_回调FAILED() {
        StoragePlayerRepository repository =
                new StoragePlayerRepository(store, new RejectingExecutorService(), logic, metrics);
        List<ProgressResult> results = new ArrayList<>();

        repository.saveProgress(new PlayerSave(1001, 9, 4, 2, Vec3.ORIGIN), SaveAudit.NONE, results::add);
        logicTasks.forEach(Runnable::run);

        assertThat(results).containsExactly(ProgressResult.FAILED);
        assertThat(writes("progress", "rejected").count()).isEqualTo(1);
    }

    @Test
    void 加载未命中与异常() {
        when(store.loadForScene(eq(1L), eq(6L), anyString(), any())).thenReturn(Optional.empty());
        when(store.loadForScene(eq(2L), eq(6L), anyString(), any())).thenThrow(new IllegalStateException("db down"));
        StoragePlayerRepository repository =
                new StoragePlayerRepository(store, new DirectExecutorService(), logic, metrics);
        List<LoadResult> results = new ArrayList<>();

        repository.load(1, 6, results::add);
        repository.load(2, 6, results::add);
        logicTasks.forEach(Runnable::run);

        assertThat(results).hasSize(2);
        assertThat(results.get(0)).isInstanceOf(LoadResult.NotFound.class);
        assertThat(results.get(1)).isInstanceOf(LoadResult.Failed.class);
    }

    @Test
    void 存储线程池拒绝_按加载失败异步回调() {
        StoragePlayerRepository repository =
                new StoragePlayerRepository(store, new RejectingExecutorService(), logic, metrics);
        List<LoadResult> results = new ArrayList<>();

        repository.load(1, 6, results::add);

        assertThat(results).isEmpty();
        logicTasks.forEach(Runnable::run);
        assertThat(results).singleElement().isInstanceOf(LoadResult.Failed.class);
    }

    @Test
    void 最终登记带上原epoch完整标量与冻结bytes_回执在逻辑线程明确区分持久接管和已应用() {
        when(store.registerFinalSave(any(), any(), any(), anyString(), any())).thenReturn(finalReceipt(FinalSaveStatus.APPLIED));
        StoragePlayerRepository repository =
                new StoragePlayerRepository(store, new DirectExecutorService(), logic, metrics);
        List<FinalSaveRegistration> results = new ArrayList<>();
        PlayerState state = PlayerState.newBuilder().setFacing(Facing.newBuilder().setX(0.5)).build();

        repository.saveFinal(new PlayerSave(1001, 9, 4, 2, new Vec3(7, 8, 9), state), SaveAudit.NONE, results::add);

        ArgumentCaptor<PlayerRow> row = ArgumentCaptor.forClass(PlayerRow.class);
        ArgumentCaptor<byte[]> bytes = ArgumentCaptor.forClass(byte[].class);
        verify(store).registerFinalSave(row.capture(), bytes.capture(), any(), eq("test-repository"), any());
        assertThat(row.getValue().getPlayerId()).isEqualTo(1001L);
        assertThat(row.getValue().getOwnerEpoch()).isEqualTo(9L);
        assertThat(row.getValue().getLevel()).isEqualTo(4);
        assertThat(row.getValue().getSceneConfigId()).isEqualTo(2);
        assertThat(row.getValue().getPosX()).isEqualTo(7);
        assertThat(row.getValue().getPosY()).isEqualTo(8);
        assertThat(row.getValue().getPosZ()).isEqualTo(9);
        assertThat(bytes.getValue()).containsExactly(state.toByteArray());
        assertThat(results).isEmpty();
        logicTasks.forEach(Runnable::run);
        assertThat(results).singleElement().isInstanceOfSatisfying(FinalSaveRegistration.Durable.class,
                durable -> assertThat(durable.applied()).isTrue());
        verify(store, never()).saveStateAndRelease(any(), any());
        assertThat(repository.writeFailures()).isZero();
        assertThat(repository.unregisteredFinalCount()).isZero();
    }

    @Test
    void 最终冻结坐标非有限明确冲突并保留_不能擅自改成原点冒保存成功() {
        StoragePlayerRepository repository =
                new StoragePlayerRepository(store, new DirectExecutorService(), logic, metrics);
        List<FinalSaveRegistration> results = new ArrayList<>();

        repository.saveFinal(new PlayerSave(1001, 9, 4, 2, new Vec3(7, Double.NaN, Double.NEGATIVE_INFINITY)), SaveAudit.NONE, results::add);

        assertThat(results).isEmpty();
        logicTasks.forEach(Runnable::run);
        assertThat(results).containsExactly(new FinalSaveRegistration.Conflict());
        assertThat(repository.unregisteredFinalCount()).isEqualTo(1);
        verify(store, never()).registerFinalSave(any(), any(), any(), anyString(), any());
        verify(store, never()).releaseOwnership(anyLong(), anyLong());
        assertThat(repository.writeFailures()).isEqualTo(1);
    }

    private static FinalSaveReceipt finalReceipt(FinalSaveStatus status) {
        return new FinalSaveReceipt(status, 1001, 9, 1, "test-repository", "a".repeat(64));
    }

    private final AtomicLong finalClock = new AtomicLong(1_000);

    private StoragePlayerRepository finalRepository(ExecutorService executor) {
        return new StoragePlayerRepository(store, executor, logic,
                new StoragePlayerRepository.RetryPolicy(3, Duration.ofMillis(200), Duration.ofSeconds(5)),
                HandOffSettings.DEFAULT,
                millis -> { throw new AssertionError("最终接管不得在工作线程阻塞sleep重试"); },
                backoff -> 0, () -> nanos[0], finalClock::get, metrics);
    }

    /** 捕获已有调度接缝，由测试推进一轮，绝不启动真实调度线程。 */
    private Runnable finalRecoveryTick(StoragePlayerRepository repository) {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        ScheduledFuture<?> future = mock(ScheduledFuture.class);
        doReturn(future).when(scheduler).scheduleWithFixedDelay(any(Runnable.class), eq(0L), eq(500L), eq(TimeUnit.MILLISECONDS));
        repository.startFinalRecovery(scheduler);
        ArgumentCaptor<Runnable> tick = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).scheduleWithFixedDelay(tick.capture(), eq(0L), eq(500L), eq(TimeUnit.MILLISECONDS));
        return tick.getValue();
    }

    // ------------------------------------------------------------------ 写失败：重试与记录

    private final List<Long> sleeps = new ArrayList<>();
    private final long[] nanos = {0};

    private StoragePlayerRepository retrying(ExecutorService executor) {
        return new StoragePlayerRepository(store, executor, logic,
                new StoragePlayerRepository.RetryPolicy(3, Duration.ofMillis(200), Duration.ofSeconds(5)),
                millis -> {
                    sleeps.add(millis);
                    nanos[0] += TimeUnit.MILLISECONDS.toNanos(millis);
                }, backoff -> 0, () -> nanos[0], metrics);
    }

    private Timer writes(String op, String result) {
        return meters.get("game.scene.storage.writes").tag("op", op).tag("result", result).timer();
    }

    @Test
    void 最终登记开事务取不到连接保留冻结_下一轮以相同bytes和原epoch重新认重() {
        when(store.registerFinalSave(any(), any(), any(), anyString(), any()))
                .thenThrow(new CannotCreateTransactionException("开事务失败", new IllegalStateException("连接池等待超时")))
                .thenReturn(finalReceipt(FinalSaveStatus.APPLIED));
        StoragePlayerRepository repository = finalRepository(new DirectExecutorService());
        Runnable tick = finalRecoveryTick(repository);
        List<FinalSaveRegistration> results = new ArrayList<>();
        PlayerSave frozen = new PlayerSave(1001, 9, 4, 2, new Vec3(7, 8, 9));

        repository.saveFinal(frozen, SaveAudit.NONE, results::add);
        assertThat(results).isEmpty();
        assertThat(repository.unregisteredFinalCount()).isEqualTo(1);
        verify(store, times(1)).registerFinalSave(any(), any(), any(), anyString(), any());
        finalClock.addAndGet(60_000);
        tick.run();
        logicTasks.forEach(Runnable::run);

        ArgumentCaptor<byte[]> bytes = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<PlayerRow> rows = ArgumentCaptor.forClass(PlayerRow.class);
        verify(store, times(2)).registerFinalSave(rows.capture(), bytes.capture(), any(), eq("test-repository"), any());
        assertThat(bytes.getAllValues()).allSatisfy(raw -> assertThat(raw).containsExactly(frozen.state().toByteArray()));
        assertThat(rows.getAllValues()).allSatisfy(row -> assertThat(row.getOwnerEpoch()).isEqualTo(9));
        assertThat(results).singleElement().isInstanceOf(FinalSaveRegistration.Durable.class);
        assertThat(repository.writeFailures()).isZero();
        assertThat(repository.unregisteredFinalCount()).isZero();
    }

    @Test
    void 最终登记应答不明不换请求_仍以原字节和来源认回同一个持久凭据() {
        // 此处仅模拟适配器收到异常，不把mock当成真实SQL提交/网络故障证明。
        when(store.registerFinalSave(any(), any(), any(), anyString(), any()))
                .thenThrow(new IllegalStateException("模拟SQL已经提交但应答未知"))
                .thenReturn(finalReceipt(FinalSaveStatus.APPLIED));
        StoragePlayerRepository repository = finalRepository(new DirectExecutorService());
        Runnable tick = finalRecoveryTick(repository);
        List<FinalSaveRegistration> results = new ArrayList<>();
        PlayerState state = PlayerState.newBuilder().setFacing(Facing.newBuilder().setY(0.75)).build();
        repository.saveFinal(new PlayerSave(1001, 9, 4, 2, new Vec3(7, 8, 9), state), SaveAudit.NONE, results::add);
        assertThat(results).isEmpty();
        assertThat(repository.unregisteredFinalCount()).isEqualTo(1);
        finalClock.addAndGet(60_000);
        tick.run();
        logicTasks.forEach(Runnable::run);

        ArgumentCaptor<byte[]> bytes = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<PlayerRow> rows = ArgumentCaptor.forClass(PlayerRow.class);
        verify(store, times(2)).registerFinalSave(rows.capture(), bytes.capture(), any(), eq("test-repository"), any());
        assertThat(bytes.getAllValues()).allSatisfy(raw -> assertThat(raw).containsExactly(state.toByteArray()));
        assertThat(rows.getAllValues()).allSatisfy(row -> {
            assertThat(row.getPlayerId()).isEqualTo(1001);
            assertThat(row.getOwnerEpoch()).isEqualTo(9);
        });
        assertThat(results).singleElement().isInstanceOf(FinalSaveRegistration.Durable.class);
        assertThat(repository.unregisteredFinalCount()).isZero();
        verify(store, never()).releaseOwnership(anyLong(), anyLong());
    }

    @Test
    void 在线存盘失败只告警_不计入写丢失() {
        when(store.saveStateHeld(any(), any(), any())).thenThrow(new BadSqlGrammarException("save", "UPDATE", new SQLException("列不存在")));
        StoragePlayerRepository repository = retrying(new DirectExecutorService());
        List<ProgressResult> results = new ArrayList<>();

        repository.saveProgress(new PlayerSave(1001, 9, 4, 2, Vec3.ORIGIN), SaveAudit.NONE, results::add);
        logicTasks.forEach(Runnable::run);

        assertThat(results).containsExactly(ProgressResult.FAILED);
        assertThat(repository.writeFailures()).as("在线存盘下个周期重写，不是丢失").isZero();
        assertThat(writes("progress", "failed").count()).isEqualTo(1);
    }

    @Test
    void 存储线程池排队达到线程数两倍_不再接在线存盘() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0,
                TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        try {
            StoragePlayerRepository repository = new StoragePlayerRepository(store, pool, logic, metrics);
            pool.execute(() -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThat(repository.acceptsProgress()).isTrue();
            pool.execute(() -> { });
            assertThat(repository.acceptsProgress()).as("排队 1 < 2").isTrue();
            pool.execute(() -> { });
            assertThat(repository.acceptsProgress()).as("排队 2 = 线程数 × 2").isFalse();
        } finally {
            release.countDown();
            pool.shutdown();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void 最终登记多次瞬时失败分轮保留_确认原凭据后才报告成功() {
        when(store.registerFinalSave(any(), any(), any(), anyString(), any()))
                .thenThrow(new CannotGetJdbcConnectionException("池满"))
                .thenThrow(new QueryTimeoutException("超时"))
                .thenReturn(finalReceipt(FinalSaveStatus.APPLIED));
        StoragePlayerRepository repository = finalRepository(new DirectExecutorService());
        Runnable tick = finalRecoveryTick(repository);
        List<FinalSaveRegistration> results = new ArrayList<>();

        repository.saveFinal(new PlayerSave(1001, 9, 4, 2, new Vec3(7, 8, 9)), SaveAudit.NONE, results::add);
        for (int attempt = 1; attempt <= 2; attempt++) {
            assertThat(results).isEmpty();
            assertThat(repository.unregisteredFinalCount()).isEqualTo(1);
            verify(store, times(attempt)).registerFinalSave(any(), any(), any(), anyString(), any());
            finalClock.addAndGet(60_000);
            tick.run();
        }
        logicTasks.forEach(Runnable::run);

        verify(store, times(3)).registerFinalSave(any(), any(), any(), eq("test-repository"), any());
        assertThat(sleeps).as("最终接管按调度轮次退避，不占住线程sleep").isEmpty();
        assertThat(results).singleElement().isInstanceOf(FinalSaveRegistration.Durable.class);
        assertThat(repository.unregisteredFinalCount()).isZero();
        assertThat(repository.writeFailures()).isZero();
    }

    @Test
    void 最终登记超过原三次仍保留冻结_停机明确回Unconfirmed不冒已落库() {
        when(store.registerFinalSave(any(), any(), any(), anyString(), any())).thenThrow(new CannotGetJdbcConnectionException("库挂了"));
        StoragePlayerRepository repository = finalRepository(new DirectExecutorService());
        Runnable tick = finalRecoveryTick(repository);
        List<FinalSaveRegistration> results = new ArrayList<>();

        repository.saveFinal(new PlayerSave(1001, 9, 4, 2, new Vec3(7, 8, 9)), SaveAudit.NONE, results::add);
        for (int next = 0; next < 3; next++) {
            finalClock.addAndGet(60_000);
            tick.run();
        }

        verify(store, times(4)).registerFinalSave(any(), any(), any(), anyString(), any());
        assertThat(repository.unregisteredFinalCount()).isEqualTo(1);
        assertThat(results).isEmpty();
        assertThat(repository.writeFailures()).as("尝试耗尽不能伪称丢弃或干净退出").isZero();
        repository.closeFinalRecovery();
        logicTasks.forEach(Runnable::run);
        assertThat(results).containsExactly(new FinalSaveRegistration.Unconfirmed());
        assertThat(repository.unregisteredFinalCount()).isEqualTo(1);
        assertThat(repository.writeFailures()).isEqualTo(1);
        verify(store, never()).releaseOwnership(anyLong(), anyLong());
    }

    @Test
    void 最终登记非瞬时失败停放而不丢弃_修复前仅停机给未确认结果() {
        when(store.registerFinalSave(any(), any(), any(), anyString(), any()))
                .thenThrow(new BadSqlGrammarException("save", "UPDATE", new SQLException("列不存在")));
        StoragePlayerRepository repository = finalRepository(new DirectExecutorService());
        List<FinalSaveRegistration> results = new ArrayList<>();

        repository.saveFinal(new PlayerSave(1001, 9, 4, 2, new Vec3(7, 8, 9)), SaveAudit.NONE, results::add);

        verify(store, times(1)).registerFinalSave(any(), any(), any(), anyString(), any());
        assertThat(sleeps).isEmpty();
        assertThat(results).isEmpty();
        assertThat(repository.unregisteredFinalCount()).isEqualTo(1);
        assertThat(repository.writeFailures()).isZero();
        repository.closeFinalRecovery();
        logicTasks.forEach(Runnable::run);
        assertThat(results).containsExactly(new FinalSaveRegistration.Unconfirmed());
        assertThat(repository.writeFailures()).isEqualTo(1);
    }

    @Test
    void 最终登记SQL预算耗尽没有提交证明_保留原冻结且不能裸释放() {
        when(store.registerFinalSave(any(), any(), any(), anyString(), any())).thenReturn(finalReceipt(FinalSaveStatus.TIMED_OUT));
        StoragePlayerRepository repository = finalRepository(new DirectExecutorService());
        List<FinalSaveRegistration> results = new ArrayList<>();

        repository.saveFinal(new PlayerSave(1001, 9, 4, 2, new Vec3(7, 8, 9)), SaveAudit.NONE, results::add);

        verify(store, times(1)).registerFinalSave(any(), any(), any(), eq("test-repository"), eq(Duration.ofSeconds(2)));
        assertThat(repository.unregisteredFinalCount()).isEqualTo(1);
        assertThat(results).isEmpty();
        verify(store, never()).releaseOwnership(anyLong(), anyLong());
        repository.closeFinalRecovery();
        logicTasks.forEach(Runnable::run);
        assertThat(results).containsExactly(new FinalSaveRegistration.Unconfirmed());
        assertThat(repository.writeFailures()).isEqualTo(1);
    }

    @Test
    void 只释放归属_带epoch围栏_同样重试瞬时故障() {
        when(store.releaseOwnership(1001, 9)).thenThrow(new CannotGetJdbcConnectionException("闪断")).thenReturn(true);
        StoragePlayerRepository repository = retrying(new DirectExecutorService());

        repository.release(1001, 9);

        verify(store, times(2)).releaseOwnership(1001, 9);
        assertThat(repository.writeFailures()).isZero();
        assertThat(writes("release", "released").count()).isEqualTo(1);
    }

    @Test
    void 线程池拒绝最终登记_冻结仍被持有_关闭明确回未确认() {
        StoragePlayerRepository rejecting = finalRepository(new RejectingExecutorService());
        List<FinalSaveRegistration> results = new ArrayList<>();
        rejecting.saveFinal(new PlayerSave(1001, 9, 4, 2, new Vec3(7, 8, 9)), SaveAudit.NONE, results::add);
        assertThat(rejecting.unregisteredFinalCount()).isEqualTo(1);
        assertThat(rejecting.writeFailures()).isZero();
        assertThat(results).isEmpty();
        rejecting.closeFinalRecovery();
        logicTasks.forEach(Runnable::run);
        assertThat(results).containsExactly(new FinalSaveRegistration.Unconfirmed());
        assertThat(rejecting.writeFailures()).isEqualTo(1);
        verify(store, never()).registerFinalSave(any(), any(), any(), anyString(), any());
    }

    @Test
    void 排队最终任务被停机取消也不丢冻结_普通释放任务仍可逐条描述() {
        List<Runnable> queued = new ArrayList<>();
        StoragePlayerRepository queuing = finalRepository(new DirectExecutorService() {
            @Override
            public void execute(Runnable command) {
                queued.add(command);
            }
        });
        List<FinalSaveRegistration> results = new ArrayList<>();
        queuing.saveFinal(new PlayerSave(1001, 9, 4, 2, new Vec3(7, 8, 9)), SaveAudit.NONE, results::add);
        queuing.release(1002, 3);

        assertThat(queued).hasSize(2);
        // 最终任务由协调器持有冻结引用，不再依赖被shutdownNow丢弃的Runnable描述来找回数据。
        queuing.closeFinalRecovery();
        queued.get(0).run();
        logicTasks.forEach(Runnable::run);
        assertThat(results).containsExactly(new FinalSaveRegistration.Unconfirmed());
        assertThat(queuing.unregisteredFinalCount()).isEqualTo(1);
        verify(store, never()).registerFinalSave(any(), any(), any(), anyString(), any());
        assertThat(StoragePlayerRepository.describeDropped(queued.get(1))).hasValueSatisfying(text -> assertThat(text)
                .contains("释放").contains("1002").contains("epoch=3"));
        assertThat(StoragePlayerRepository.describeDropped(() -> { })).isEmpty();
    }

    // ------------------------------------------------------------------ 交出与探测（scene-handoff-spec §5.2）

    private final long[] wall = {1_000_000L};
    private static final PlayerSave FROZEN = new PlayerSave(1001, 9, 4, 2, new Vec3(7, 8, 9),
            PlayerState.newBuilder().setFacing(Facing.newBuilder().setX(3)).build());

    /** 墙钟与单调时钟都由测试驱动；退避等待同时推进两者。 */
    private StoragePlayerRepository handing(ExecutorService executor, Executor logicExecutor) {
        return new StoragePlayerRepository(store, executor, logicExecutor,
                new StoragePlayerRepository.RetryPolicy(3, Duration.ofMillis(200), Duration.ofSeconds(5)),
                HandOffSettings.DEFAULT,
                millis -> {
                    sleeps.add(millis);
                    nanos[0] += TimeUnit.MILLISECONDS.toNanos(millis);
                    wall[0] += millis;
                }, backoff -> 0, () -> nanos[0], () -> wall[0], metrics);
    }

    private StoragePlayerRepository handing() {
        return handing(new DirectExecutorService(), logic);
    }

    private HandOffResult attemptHandOff() {
        return attemptHandOff(HandOffMode.HOLD);
    }

    /** 按模式取一次交出尝试的桩。 */
    private HandOffResult attemptHandOff(HandOffMode mode) {
        return store.handOffOwnership(any(), any(), any(), anyLong(), anyLong(), any(), eq(mode));
    }

    private <T> List<T> runLogic(List<T> results) {
        new ArrayList<>(logicTasks).forEach(Runnable::run);
        logicTasks.clear();
        return results;
    }

    private static HandOffOutcome.Failed failed(long firstAttemptNanos, Long... leases) {
        return new HandOffOutcome.Failed(1001, 9, new HandOffAttempts(firstAttemptNanos, List.of(leases)));
    }

    @Test
    void 交出成功_带冻结快照与围栏_新租约是现在加租约_剩余租约下限是现在加安全边际_结局投递回逻辑线程() {
        when(attemptHandOff()).thenReturn(new HandOffResult.HandedOff(10));
        List<HandOffOutcome> results = new ArrayList<>();

        handing().handOff(FROZEN, SaveAudit.NONE, HandOffMode.HOLD, results::add);

        assertThat(results).as("回调不在调用栈内").isEmpty();
        assertThat(runLogic(results)).containsExactly(new HandOffOutcome.HandedOff(10));
        ArgumentCaptor<PlayerRow> row = ArgumentCaptor.forClass(PlayerRow.class);
        verify(store).handOffOwnership(row.capture(), eq(FROZEN.state()), eq(List.of()), eq(1_030_000L), eq(1_015_000L),
                eq(Duration.ofSeconds(3)), eq(HandOffMode.HOLD));
        assertThat(row.getValue().getPlayerId()).isEqualTo(1001L);
        assertThat(row.getValue().getOwnerEpoch()).isEqualTo(9L);
        assertThat(row.getValue().getSceneConfigId()).isEqualTo(2);
        assertThat(row.getValue().getPosX()).isEqualTo(7);
        assertThat(writes("handoff", "handed_off").count()).isEqualTo(1);
    }

    @Test
    void 交出没提交_租约不足与围栏拒绝原样回报_不重试() {
        when(attemptHandOff())
                .thenReturn(new HandOffResult.LeaseTooShort(new OwnerState(9, false, 1_010_000)))
                .thenReturn(new HandOffResult.Fenced(new OwnerState(12, false, 1_030_000)))
                .thenReturn(new HandOffResult.Fenced(null));
        StoragePlayerRepository repository = handing();
        List<HandOffOutcome> results = new ArrayList<>();

        repository.handOff(FROZEN, SaveAudit.NONE, HandOffMode.HOLD, results::add);
        repository.handOff(FROZEN, SaveAudit.NONE, HandOffMode.HOLD, results::add);
        repository.handOff(FROZEN, SaveAudit.NONE, HandOffMode.HOLD, results::add);

        assertThat(runLogic(results)).containsExactly(new HandOffOutcome.LeaseTooShort(), new HandOffOutcome.Fenced(),
                new HandOffOutcome.Fenced());
        assertThat(sleeps).isEmpty();
        assertThat(writes("handoff", "lease_too_short").count()).isEqualTo(1);
        assertThat(writes("handoff", "fenced").count()).isEqualTo(2);
    }

    @Test
    void 重试改判_第一次已提交但应答丢失_第二次读到E加1未释放且租约是第一次写下的_回已交出() {
        when(attemptHandOff())
                .thenThrow(new QueryTimeoutException("提交应答丢失"))
                .thenReturn(new HandOffResult.Fenced(new OwnerState(10, false, 1_030_000)));
        List<HandOffOutcome> results = new ArrayList<>();

        handing().handOff(FROZEN, SaveAudit.NONE, HandOffMode.HOLD, results::add);

        assertThat(runLogic(results)).containsExactly(new HandOffOutcome.HandedOff(10));
        verify(store).handOffOwnership(any(), any(), any(), eq(1_030_000L), anyLong(), any(), any());
        verify(store).handOffOwnership(any(), any(), any(), eq(1_030_200L), eq(1_015_200L), any(), any());
        assertThat(writes("handoff", "handed_off").count()).isEqualTo(1);
        assertThat(writes("handoff", "fenced").count()).isZero();
    }

    @Test
    void 重试不改判_租约不是自己写的_或已释放_或epoch不是E加1_或就是本次尝试的值() {
        StoragePlayerRepository repository = handing();
        List<HandOffOutcome> results = new ArrayList<>();
        for (OwnerState other : List.of(new OwnerState(10, false, 999), new OwnerState(10, true, 1_030_000),
                new OwnerState(11, false, 1_030_000))) {
            org.mockito.Mockito.reset(store);
            wall[0] = 1_000_000;
            when(attemptHandOff()).thenThrow(new QueryTimeoutException("应答丢失"))
                    .thenReturn(new HandOffResult.Fenced(other));
            repository.handOff(FROZEN, SaveAudit.NONE, HandOffMode.HOLD, results::add);
        }
        org.mockito.Mockito.reset(store);
        wall[0] = 1_000_000;
        when(attemptHandOff()).thenReturn(new HandOffResult.Fenced(new OwnerState(10, false, 1_030_000)));
        repository.handOff(FROZEN, SaveAudit.NONE, HandOffMode.HOLD, results::add);

        assertThat(runLogic(results)).as("第一次尝试影响 0 行时库里的租约值不可能是它写的").containsOnly(new HandOffOutcome.Fenced())
                .hasSize(4);
    }

    @Test
    void 交出重试用尽_结局不明_带上首次尝试时刻与每次的租约值_不计入写丢失() {
        nanos[0] = 7_000;
        when(attemptHandOff()).thenThrow(new CannotGetJdbcConnectionException("库挂了"));
        List<HandOffOutcome> results = new ArrayList<>();

        StoragePlayerRepository repository = handing();
        repository.handOff(FROZEN, SaveAudit.NONE, HandOffMode.HOLD, results::add);

        assertThat(runLogic(results)).containsExactly(failed(7_000, 1_030_000L, 1_030_200L, 1_030_600L));
        assertThat(sleeps).containsExactly(200L, 400L);
        assertThat(repository.writeFailures()).isZero();
        assertThat(writes("handoff", "failed").count()).isEqualTo(1);
    }

    @Test
    void 交出被线程池拒绝_结局不明但尝试为空_探测不读库直接判没提交() {
        StoragePlayerRepository repository = handing(new RejectingExecutorService(), logic);
        List<HandOffOutcome> handOffs = new ArrayList<>();

        repository.handOff(FROZEN, SaveAudit.NONE, HandOffMode.HOLD, handOffs::add);
        assertThat(handOffs).as("仍异步回调").isEmpty();
        HandOffOutcome outcome = runLogic(handOffs).get(0);
        assertThat(outcome).isEqualTo(new HandOffOutcome.Failed(1001, 9, new HandOffAttempts(0, List.of())));

        List<ProbeOutcome> probes = new ArrayList<>();
        repository.probe((HandOffOutcome.Failed) outcome, probes::add);
        assertThat(probes).isEmpty();
        assertThat(runLogic(probes)).containsExactly(new ProbeOutcome.NotCommitted());
        verify(store, org.mockito.Mockito.never()).probeOwnership(anyLong(), any());
        assertThat(writes("handoff", "rejected").count()).isEqualTo(1);
        assertThat(writes("probe", "not_committed").count()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ 交出并释放（批次 5.4，zone-travel-spec §5.2、§11.2）

    private static final HandOffOutcome HANDED_OFF = new HandOffOutcome.HandedOff(10);
    private static final HandOffOutcome FENCED = new HandOffOutcome.Fenced();
    private static final HandOffOutcome SUPERSEDED = new HandOffOutcome.Superseded();

    private static HandOffOutcome.Failed failed(HandOffMode mode, long firstAttemptNanos, Long... leases) {
        return new HandOffOutcome.Failed(1001, 9, new HandOffAttempts(firstAttemptNanos, List.of(leases)), mode);
    }

    private long storageWrites(String op) {
        return meters.find("game.scene.storage.writes").tag("op", op).timers().stream().mapToLong(Timer::count).sum();
    }

    @Test
    void 交出并释放_发RELEASE事务_租约与安全边际同HOLD_不发HOLD事务_不释放_结局投递回逻辑线程() throws Exception {
        when(attemptHandOff(HandOffMode.RELEASE)).thenReturn(new HandOffResult.HandedOff(10));
        StoragePlayerRepository repository = handing();
        List<HandOffOutcome> results = new ArrayList<>();

        repository.handOff(FROZEN, SaveAudit.NONE, HandOffMode.RELEASE, results::add);

        assertThat(results).as("回调不在调用栈内").isEmpty();
        assertThat(runLogic(results)).containsExactly(HANDED_OFF);
        ArgumentCaptor<PlayerRow> row = ArgumentCaptor.forClass(PlayerRow.class);
        verify(store).handOffOwnership(row.capture(), eq(FROZEN.state()), eq(List.of()), eq(1_030_000L), eq(1_015_000L),
                eq(Duration.ofSeconds(3)), eq(HandOffMode.RELEASE));
        verify(store, never()).handOffOwnership(any(), any(), any(), anyLong(), anyLong(), any(), eq(HandOffMode.HOLD));
        verify(store, never()).releaseOwnership(anyLong(), anyLong());
        assertThat(row.getValue().getPlayerId()).isEqualTo(1001L);
        assertThat(row.getValue().getOwnerEpoch()).as("围栏是交出方持有的 E").isEqualTo(9L);
        assertThat(row.getValue().getSceneConfigId()).isEqualTo(2);
        assertThat(row.getValue().getPosX()).isEqualTo(7);
        assertThat(writes("handoff", "handed_off").count()).isEqualTo(1);
        assertThat(repository.writeFailures()).isZero();
        assertThat(repository.awaitTransfersSettled(TimeUnit.SECONDS.toNanos(5))).isZero();
    }

    /**
     * 重试改判逐格（zone-travel-spec §5.2 的表）：第一次尝试以超时失败（结局不明，写下 L1 = 1_030_000），第二次尝试（L2 = 1_030_200）
     * 回 Fenced 并带着同一事务里加锁读到的那一行。E = 9。两种模式各查各的表：HOLD 的行为与 5.2 逐字相同。
     */
    @Test
    void 重试改判表_逐格_两种模式各按各的表() {
        record Cell(String what, OwnerState read, HandOffOutcome hold, HandOffOutcome release) {
        }
        List<Cell> table = List.of(
                new Cell("(E+1, 未释放, L1)", new OwnerState(10, false, 1_030_000), HANDED_OFF, FENCED),
                new Cell("(E+1, 已释放, L1)", new OwnerState(10, true, 1_030_000), FENCED, HANDED_OFF),
                new Cell("(E+1, 未释放, 别人的租约值)", new OwnerState(10, false, 1_031_234), FENCED, FENCED),
                new Cell("(E+1, 已释放, 别人的租约值)", new OwnerState(10, true, 1_031_234), FENCED, FENCED),
                new Cell("(E+1, 已释放, 本次尝试的 L2)", new OwnerState(10, true, 1_030_200), FENCED, FENCED),
                new Cell("(E+2, 未释放, *)", new OwnerState(11, false, 1_030_000), FENCED, SUPERSEDED),
                new Cell("(E+2, 已释放, *)", new OwnerState(11, true, 1_030_000), FENCED, SUPERSEDED),
                new Cell("(E+7, 未释放, *)", new OwnerState(16, false, 1), FENCED, SUPERSEDED),
                new Cell("(2^64−1, 未释放, *)：epoch 按无符号比", new OwnerState(-1L, false, 1), FENCED, SUPERSEDED),
                new Cell("(E, 已释放, *)", new OwnerState(9, true, 1_030_000), FENCED, FENCED),
                new Cell("玩家不存在", null, FENCED, FENCED));
        StoragePlayerRepository repository = handing();
        for (Cell cell : table) {
            for (HandOffMode mode : HandOffMode.values()) {
                org.mockito.Mockito.reset(store);
                wall[0] = 1_000_000;
                when(attemptHandOff(mode)).thenThrow(new QueryTimeoutException("提交应答丢失"))
                        .thenReturn(new HandOffResult.Fenced(cell.read()));
                List<HandOffOutcome> results = new ArrayList<>();

                repository.handOff(FROZEN, SaveAudit.NONE, mode, results::add);

                assertThat(runLogic(results)).as("%s / %s", cell.what(), mode)
                        .containsExactly(mode == HandOffMode.HOLD ? cell.hold() : cell.release());
                verify(store, never()).releaseOwnership(anyLong(), anyLong());
            }
        }
        assertThat(writes("handoff", "superseded").count()).isEqualTo(4);
        assertThat(writes("handoff", "handed_off").count()).isEqualTo(2);
        assertThat(writes("handoff", "fenced").count()).isEqualTo(table.size() * 2 - 6);
    }

    /** 没有结局不明的更早尝试时，读到 ≥ E+2 就是被围栏拒（epoch 在这次交出之前就被夺走了），不是 Superseded；没提交的两种结果不看模式。 */
    @Test
    void 交出并释放_第一次尝试就读到E加2是Fenced不是Superseded_租约不足原样回报_不重试() {
        when(attemptHandOff(HandOffMode.RELEASE))
                .thenReturn(new HandOffResult.Fenced(new OwnerState(11, false, 1)))
                .thenReturn(new HandOffResult.Fenced(new OwnerState(10, true, 1_030_000)))
                .thenReturn(new HandOffResult.LeaseTooShort(new OwnerState(9, false, 1_010_000)));
        StoragePlayerRepository repository = handing();
        List<HandOffOutcome> results = new ArrayList<>();

        repository.handOff(FROZEN, SaveAudit.NONE, HandOffMode.RELEASE, results::add);
        repository.handOff(FROZEN, SaveAudit.NONE, HandOffMode.RELEASE, results::add);
        repository.handOff(FROZEN, SaveAudit.NONE, HandOffMode.RELEASE, results::add);

        assertThat(runLogic(results)).as("第二次：本次尝试影响 0 行，库里的租约值不可能是它写的")
                .containsExactly(FENCED, FENCED, new HandOffOutcome.LeaseTooShort());
        assertThat(sleeps).isEmpty();
        assertThat(writes("handoff", "superseded").count()).isZero();
        assertThat(writes("handoff", "fenced").count()).isEqualTo(2);
        assertThat(writes("handoff", "lease_too_short").count()).isEqualTo(1);
    }

    @Test
    void 交出并释放_重试用尽_结局不明带RELEASE模式与每次的租约值_探测按RELEASE的表认回已交出() throws Exception {
        nanos[0] = 7_000;
        when(attemptHandOff(HandOffMode.RELEASE)).thenThrow(new CannotGetJdbcConnectionException("库挂了"));
        when(store.probeOwnership(1001, Duration.ofSeconds(3))).thenReturn(Optional.of(new OwnerState(10, true, 1_030_200)));
        StoragePlayerRepository repository = handing();
        List<HandOffOutcome> handOffs = new ArrayList<>();

        repository.handOff(FROZEN, SaveAudit.NONE, HandOffMode.RELEASE, handOffs::add);

        HandOffOutcome outcome = runLogic(handOffs).get(0);
        assertThat(outcome).isEqualTo(failed(HandOffMode.RELEASE, 7_000, 1_030_000L, 1_030_200L, 1_030_600L));
        assertThat(repository.writeFailures()).isZero();
        assertThat(writes("handoff", "failed").count()).isEqualTo(1);

        List<ProbeOutcome> probes = new ArrayList<>();
        repository.probe((HandOffOutcome.Failed) outcome, probes::add);
        assertThat(probes).as("回调不在调用栈内").isEmpty();
        assertThat(runLogic(probes)).containsExactly(new ProbeOutcome.HandedOff(10));
        verify(store, never()).releaseOwnership(anyLong(), anyLong());
        assertThat(writes("probe", "handed_off").count()).isEqualTo(1);
        assertThat(repository.awaitTransfersSettled(TimeUnit.SECONDS.toNanos(5))).isZero();
    }

    @Test
    void 交出并释放被线程池拒绝_结局不明带RELEASE模式且尝试为空_探测不读库直接判没提交() throws Exception {
        StoragePlayerRepository repository = handing(new RejectingExecutorService(), logic);
        List<HandOffOutcome> handOffs = new ArrayList<>();

        repository.handOff(FROZEN, SaveAudit.NONE, HandOffMode.RELEASE, handOffs::add);

        assertThat(handOffs).as("仍异步回调").isEmpty();
        HandOffOutcome outcome = runLogic(handOffs).get(0);
        assertThat(outcome).isEqualTo(new HandOffOutcome.Failed(1001, 9, new HandOffAttempts(0, List.of()), HandOffMode.RELEASE));
        assertThat(outcome).as("模式不同就不是同一个结局").isNotEqualTo(new HandOffOutcome.Failed(1001, 9, new HandOffAttempts(0, List.of())));

        List<ProbeOutcome> probes = new ArrayList<>();
        repository.probe((HandOffOutcome.Failed) outcome, probes::add);
        assertThat(runLogic(probes)).containsExactly(new ProbeOutcome.NotCommitted());
        verify(store, never()).probeOwnership(anyLong(), any());
        verify(store, never()).releaseOwnership(anyLong(), anyLong());
        assertThat(writes("handoff", "rejected").count()).isEqualTo(1);
        assertThat(writes("probe", "not_committed").count()).isEqualTo(1);
        assertThat(repository.awaitTransfersSettled(TimeUnit.SECONDS.toNanos(5))).isZero();
    }

    /** 探测逐格（zone-travel-spec §5.2 的表）：这次交出写过 L1 = 1_030_000、L2 = 1_030_200，E = 9。 */
    @Test
    void 探测表_逐格_两种模式各按各的表() {
        ProbeOutcome notCommitted = new ProbeOutcome.NotCommitted();
        ProbeOutcome handedOff = new ProbeOutcome.HandedOff(10);
        ProbeOutcome superseded = new ProbeOutcome.Superseded();
        ProbeOutcome lost = new ProbeOutcome.Lost();
        record Cell(String what, Optional<OwnerState> read, ProbeOutcome hold, ProbeOutcome release) {
        }
        List<Cell> table = List.of(
                new Cell("(E, 未释放, *)", Optional.of(new OwnerState(9, false, 1_029_000)), notCommitted, notCommitted),
                new Cell("(E+1, 未释放, L2)", Optional.of(new OwnerState(10, false, 1_030_200)), handedOff, lost),
                new Cell("(E+1, 已释放, L1)", Optional.of(new OwnerState(10, true, 1_030_000)), lost, handedOff),
                new Cell("(E+1, 已释放, 别人的租约值)", Optional.of(new OwnerState(10, true, 1_031_234)), lost, lost),
                new Cell("(E+1, 未释放, 别人的租约值)", Optional.of(new OwnerState(10, false, 1_031_234)), lost, lost),
                new Cell("(E+2, 未释放, *)", Optional.of(new OwnerState(11, false, 1_030_000)), lost, superseded),
                new Cell("(E+2, 已释放, *)", Optional.of(new OwnerState(11, true, 1_030_000)), lost, superseded),
                new Cell("(2^64−1, 未释放, *)：epoch 按无符号比", Optional.of(new OwnerState(-1L, false, 1)), lost, superseded),
                new Cell("(E, 已释放, *)", Optional.of(new OwnerState(9, true, 1_030_000)), lost, lost),
                new Cell("玩家不存在", Optional.empty(), lost, lost));
        StoragePlayerRepository repository = handing();
        for (Cell cell : table) {
            for (HandOffMode mode : HandOffMode.values()) {
                org.mockito.Mockito.reset(store);
                when(store.probeOwnership(1001, Duration.ofSeconds(3))).thenReturn(cell.read());
                List<ProbeOutcome> results = new ArrayList<>();

                repository.probe(failed(mode, 0, 1_030_000L, 1_030_200L), results::add);

                assertThat(results).as("回调不在调用栈内").isEmpty();
                assertThat(runLogic(results)).as("%s / %s", cell.what(), mode)
                        .containsExactly(mode == HandOffMode.HOLD ? cell.hold() : cell.release());
                verify(store, never()).releaseOwnership(anyLong(), anyLong());
            }
        }
        assertThat(writes("probe", "superseded").count()).isEqualTo(3);
        assertThat(writes("probe", "handed_off").count()).isEqualTo(2);
        assertThat(writes("probe", "not_committed").count()).isEqualTo(2);
        assertThat(writes("probe", "lost").count()).isEqualTo(table.size() * 2 - 7);
    }

    @Test
    void 探测_交出并释放_一直读不到_到截止判失去() {
        when(store.probeOwnership(anyLong(), any())).thenAnswer(inv -> {
            nanos[0] += Duration.ofSeconds(3).toNanos();
            throw new QueryTimeoutException("锁一直被占");
        });
        List<ProbeOutcome> results = new ArrayList<>();

        handing().probe(failed(HandOffMode.RELEASE, 0, 1_030_000L), results::add);

        assertThat(runLogic(results)).containsExactly(new ProbeOutcome.Lost());
        verify(store, times(4)).probeOwnership(anyLong(), any());
        assertThat(writes("probe", "lost").count()).isEqualTo(1);
    }

    /**
     * 结局投递被拒（逻辑线程已停）：交出并释放提交时 E+1 已释放，「已交出」的结局投递不到时什么都不做（不像 HOLD 那样在存储线程上释放 E+1），
     * 其余结局照常丢弃；在途计数照样归零。
     */
    @Test
    void 结局投递被拒_交出并释放什么都不释放_在途计数归零() throws Exception {
        Executor stopped = task -> {
            throw new RejectedExecutionException("逻辑线程已停");
        };
        when(attemptHandOff(HandOffMode.RELEASE)).thenReturn(new HandOffResult.HandedOff(10))
                .thenReturn(new HandOffResult.Fenced(new OwnerState(12, false, 1)));
        when(store.probeOwnership(anyLong(), any())).thenReturn(Optional.of(new OwnerState(10, true, 1_030_000)))
                .thenReturn(Optional.of(new OwnerState(11, false, 1_029_000)))
                .thenReturn(Optional.of(new OwnerState(9, false, 1_029_000)));
        StoragePlayerRepository repository = handing(new DirectExecutorService(), stopped);

        repository.handOff(FROZEN, SaveAudit.NONE, HandOffMode.RELEASE, outcome -> {
            throw new AssertionError("不该执行");
        });
        repository.handOff(FROZEN, SaveAudit.NONE, HandOffMode.RELEASE, outcome -> {
            throw new AssertionError("不该执行");
        });
        for (int i = 0; i < 3; i++) {
            repository.probe(failed(HandOffMode.RELEASE, 0, 1_030_000L), outcome -> {
                throw new AssertionError("不该执行");
            });
        }

        verify(store, never()).releaseOwnership(anyLong(), anyLong());
        assertThat(storageWrites("release")).as("没有任何释放任务").isZero();
        assertThat(writes("handoff", "handed_off").count()).isEqualTo(1);
        assertThat(writes("probe", "handed_off").count()).isEqualTo(1);
        assertThat(writes("probe", "superseded").count()).isEqualTo(1);
        assertThat(writes("probe", "not_committed").count()).isEqualTo(1);
        assertThat(repository.awaitTransfersSettled(TimeUnit.SECONDS.toNanos(5))).isZero();
    }

    @Test
    void 停服丢弃的交出并释放与探测任务能逐条描述_带上模式() {
        List<Runnable> queued = new ArrayList<>();
        StoragePlayerRepository queuing = handing(new DirectExecutorService() {
            @Override
            public void execute(Runnable command) {
                queued.add(command);
            }
        }, logic);

        queuing.handOff(FROZEN, SaveAudit.NONE, HandOffMode.RELEASE, outcome -> { });
        queuing.probe(failed(HandOffMode.RELEASE, 0, 1_030_000L), outcome -> { });

        assertThat(StoragePlayerRepository.describeDropped(queued.get(0))).hasValueSatisfying(text -> assertThat(text)
                .contains("交出并释放").contains("1001").contains("epoch=9").contains("scene_config=2"));
        assertThat(StoragePlayerRepository.describeDropped(queued.get(1))).hasValueSatisfying(text -> assertThat(text)
                .contains("探测").contains("RELEASE").contains("1030000"));
    }

    /** 模式不给是编程错误：当场抛，不提交任务、不留在途计数。 */
    @Test
    void 交出的模式为null当场抛_不影响之后的交出() throws Exception {
        when(attemptHandOff()).thenReturn(new HandOffResult.HandedOff(10));
        StoragePlayerRepository repository = handing();
        List<HandOffOutcome> results = new ArrayList<>();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> repository.handOff(FROZEN, SaveAudit.NONE, null, results::add))
                .isInstanceOf(NullPointerException.class);
        assertThat(repository.awaitTransfersSettled(TimeUnit.SECONDS.toNanos(5))).as("抛出的那次没有留下在途计数").isZero();

        repository.handOff(FROZEN, SaveAudit.NONE, HandOffMode.HOLD, results::add);

        assertThat(runLogic(results)).containsExactly(new HandOffOutcome.HandedOff(10));
        verify(store).handOffOwnership(any(), any(), any(), anyLong(), anyLong(), any(), any());
    }

    @Test
    void 探测_读到原epoch未释放判没提交_读到E加1未释放且租约是自己写的判已交出() {
        when(store.probeOwnership(1001, Duration.ofSeconds(3)))
                .thenReturn(Optional.of(new OwnerState(9, false, 1_029_000)))
                .thenReturn(Optional.of(new OwnerState(10, false, 1_030_200)));
        StoragePlayerRepository repository = handing();
        List<ProbeOutcome> results = new ArrayList<>();

        repository.probe(failed(0, 1_030_000L, 1_030_200L), results::add);
        repository.probe(failed(0, 1_030_000L, 1_030_200L), results::add);

        assertThat(results).as("回调不在调用栈内").isEmpty();
        assertThat(runLogic(results)).containsExactly(new ProbeOutcome.NotCommitted(), new ProbeOutcome.HandedOff(10));
        assertThat(writes("probe", "not_committed").count()).isEqualTo(1);
        assertThat(writes("probe", "handed_off").count()).isEqualTo(1);
    }

    @Test
    void 探测_别人的租约值_已释放_epoch不对_玩家不存在_一律判失去() {
        when(store.probeOwnership(anyLong(), any()))
                .thenReturn(Optional.of(new OwnerState(10, false, 1_031_234)))
                .thenReturn(Optional.of(new OwnerState(10, true, 1_030_000)))
                .thenReturn(Optional.of(new OwnerState(9, true, 1_030_000)))
                .thenReturn(Optional.of(new OwnerState(11, false, 1_030_000)))
                .thenReturn(Optional.empty());
        StoragePlayerRepository repository = handing();
        List<ProbeOutcome> results = new ArrayList<>();

        for (int i = 0; i < 5; i++) {
            repository.probe(failed(0, 1_030_000L), results::add);
        }

        assertThat(runLogic(results)).hasSize(5).containsOnly(new ProbeOutcome.Lost());
        assertThat(writes("probe", "lost").count()).isEqualTo(5);
    }

    @Test
    void 探测_读失败在截止前退避重试_读到结论为止() {
        when(store.probeOwnership(anyLong(), any()))
                .thenThrow(new QueryTimeoutException("锁等待超时"))
                .thenThrow(new BadSqlGrammarException("probe", "SELECT", new SQLException("任何读失败都重试")))
                .thenReturn(Optional.of(new OwnerState(9, false, 1_029_000)));
        List<ProbeOutcome> results = new ArrayList<>();

        handing().probe(failed(0, 1_030_000L), results::add);

        assertThat(runLogic(results)).containsExactly(new ProbeOutcome.NotCommitted());
        assertThat(sleeps).containsExactly(200L, 400L);
    }

    @Test
    void 探测_一直读不到_到首次尝试起M减2秒判失去_每次读受语句时限() {
        when(store.probeOwnership(anyLong(), any())).thenAnswer(inv -> {
            nanos[0] += Duration.ofSeconds(3).toNanos();
            throw new QueryTimeoutException("锁一直被占");
        });
        List<ProbeOutcome> results = new ArrayList<>();

        handing().probe(failed(0, 1_030_000L), results::add);

        assertThat(runLogic(results)).containsExactly(new ProbeOutcome.Lost());
        // 读 0→3s、等 0.2、读 3.2→6.2、等 0.4、读 6.6→9.6、等 0.8、读 10.4→13.4 > 截止 13s
        verify(store, times(4)).probeOwnership(anyLong(), any());
        assertThat(sleeps).containsExactly(200L, 400L, 800L);
        assertThat(writes("probe", "lost").count()).isEqualTo(1);
    }

    @Test
    void 探测_截止已过也至少读一次_读到就给结论() {
        nanos[0] = Duration.ofSeconds(60).toNanos();
        when(store.probeOwnership(anyLong(), any()))
                .thenReturn(Optional.of(new OwnerState(10, false, 1_030_000)))
                .thenThrow(new QueryTimeoutException("超时"));
        StoragePlayerRepository repository = handing();
        List<ProbeOutcome> results = new ArrayList<>();

        repository.probe(failed(0, 1_030_000L), results::add);
        repository.probe(failed(0, 1_030_000L), results::add);

        assertThat(runLogic(results)).containsExactly(new ProbeOutcome.HandedOff(10), new ProbeOutcome.Lost());
        assertThat(sleeps).isEmpty();
    }

    @Test
    void 探测被线程池拒绝_判失去() {
        List<ProbeOutcome> results = new ArrayList<>();

        handing(new RejectingExecutorService(), logic).probe(failed(0, 1_030_000L), results::add);

        assertThat(runLogic(results)).containsExactly(new ProbeOutcome.Lost());
        assertThat(writes("probe", "rejected").count()).isEqualTo(1);
    }

    @Test
    void 结局投递被拒_已交出的由存储线程带围栏释放新epoch_其余结局只丢弃() {
        Executor stopped = task -> {
            throw new RejectedExecutionException("逻辑线程已停");
        };
        when(attemptHandOff()).thenReturn(new HandOffResult.HandedOff(10))
                .thenReturn(new HandOffResult.Fenced(new OwnerState(12, false, 1)));
        when(store.probeOwnership(anyLong(), any())).thenReturn(Optional.of(new OwnerState(10, false, 1_030_000)))
                .thenReturn(Optional.of(new OwnerState(9, false, 1_029_000)));
        when(store.releaseOwnership(1001, 10)).thenReturn(true);
        StoragePlayerRepository repository = handing(new DirectExecutorService(), stopped);

        repository.handOff(FROZEN, SaveAudit.NONE, HandOffMode.HOLD, outcome -> { });
        repository.handOff(FROZEN, SaveAudit.NONE, HandOffMode.HOLD, outcome -> { });
        repository.probe(failed(0, 1_030_000L), outcome -> { });
        repository.probe(failed(0, 1_030_000L), outcome -> { });

        verify(store, times(2)).releaseOwnership(1001, 10);
        verify(store, times(2)).releaseOwnership(anyLong(), anyLong());
        assertThat(writes("release", "released").count()).isEqualTo(2);
    }

    @Test
    void 停服丢弃的交出与探测任务能逐条描述() {
        List<Runnable> queued = new ArrayList<>();
        StoragePlayerRepository queuing = handing(new DirectExecutorService() {
            @Override
            public void execute(Runnable command) {
                queued.add(command);
            }
        }, logic);

        queuing.handOff(FROZEN, SaveAudit.NONE, HandOffMode.HOLD, outcome -> { });
        queuing.probe(failed(0, 1_030_000L), outcome -> { });

        assertThat(StoragePlayerRepository.describeDropped(queued.get(0))).hasValueSatisfying(text -> assertThat(text)
                .contains("交出").contains("1001").contains("epoch=9").contains("scene_config=2"));
        assertThat(StoragePlayerRepository.describeDropped(queued.get(1))).hasValueSatisfying(text -> assertThat(text)
                .contains("探测").contains("1001").contains("1030000"));
    }

    @Test
    void 事务时限到期按瞬时故障重试() {
        assertThat(StoragePlayerRepository.isTransient(new TransactionTimedOutException("事务时限已到"))).isTrue();
        assertThat(StoragePlayerRepository.isTransient(new QueryTimeoutException("语句超时"))).isTrue();
        assertThat(StoragePlayerRepository.isTransient(new IllegalStateException("交出后 epoch 不是 E+1"))).isFalse();
    }

    /** 同步执行的线程池替身。 */
    private static class DirectExecutorService extends AbstractExecutorService {

        @Override
        public void execute(Runnable command) {
            command.run();
        }

        @Override
        public void shutdown() {
        }

        @Override
        public List<Runnable> shutdownNow() {
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }
    }

    /** 队列已满的线程池替身。 */
    private static final class RejectingExecutorService extends DirectExecutorService {

        @Override
        public void execute(Runnable command) {
            throw new RejectedExecutionException("满");
        }
    }
}
