package com.game.match.tournament;

import com.game.common.workshard.LoopLiveness;
import com.game.match.tournament.TournamentStore.LaunchSpec;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * 群仙问道赛的后台驱动，每 5 秒一拍（与 Go {@code StartTournamentLoop} 一致）：推进赛季、放掉超时没开出局的就绪、开到点的下一局、
 * 撤离线队的等待单、整池配对并开局。每一步出错只记日志、不挡后面的，下一拍接着做。开打以后等不到战果的局由成局侧到期作废，不归这里。
 *
 * <p>平时只有一个副本在跑（{@code owner}），这只为省重复劳动；换手时两个副本一起跑也不会出错，每一步都在自己的事务里锁行复核。
 */
public final class TournamentSeasonDriver implements SmartLifecycle, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(TournamentSeasonDriver.class);
    private static final long INTERVAL_MS = 5_000;

    @FunctionalInterface
    private interface Step {
        void run() throws SQLException;
    }

    /** 产出开局规格的一步：陆续放进 {@code out}，中途可能出错。 */
    @FunctionalInterface
    private interface LaunchingStep {
        void run(List<LaunchSpec> out) throws SQLException;
    }

    private final TournamentStore store;
    private final LongSupplier ids;
    private final BooleanSupplier owner;
    private final Consumer<LaunchSpec> launcher;
    private final LoopLiveness liveness;
    private volatile boolean stopping;
    private volatile long stageEndMs;
    private ScheduledExecutorService scheduler;

    /**
     * @param ids      永久号发号器，0 表示没发出来
     * @param owner    这一拍归不归本副本
     * @param launcher 为一次就绪开局；自己处理失败，不抛异常
     */
    public TournamentSeasonDriver(TournamentStore store, LongSupplier ids, BooleanSupplier owner, Consumer<LaunchSpec> launcher,
                                  LoopLiveness liveness) {
        this.store = store;
        this.ids = ids;
        this.owner = owner;
        this.launcher = launcher;
        this.liveness = liveness;
    }

    /**
     * 当前阶段该在什么时刻结束（Unix 秒），还没读到是 0。每个副本都报，不看归谁推进：没有副本在推进、推进一直出错、有局落不了定、库读不到，
     * 它都会停在过去，告警 {@code MatchTournamentStageOverdue} 据此响。
     */
    public long stageEndEpochSeconds() {
        return stageEndMs / 1000;
    }

    void tick() {
        step("stage end read", () -> stageEndMs = TournamentViews.stageEndMs(store.currentSeason()));
        if (!owner.getAsBoolean()) {
            return;
        }
        step("season advance", () -> {
            try {
                store.advanceSeason(0L, ids);
            } catch (TournamentSeasons.GamesInFlightException waiting) {
                // 还有对局已就绪或在打，阶段先不切，是正常等待
            }
        });
        step("stale ready release", store::releaseStale);
        launching("due intermissions", store::takeDueIntermissions);
        step("offline entry withdraw", store::withdrawOffline);
        launching("qualifier pairing", out -> store.pair(TournamentSql.PHASE_QUALIFIER, 0L, out));
        launching("warmup pairing", out -> store.pair(TournamentSql.PHASE_WARMUP, 0L, out));
    }

    private void step(String name, Step work) {
        if (stopping) {
            return;
        }
        try {
            work.run();
        } catch (SQLException | RuntimeException e) {
            if (!stopping) {
                log.error("[tournament] driver step failed: {}", name, e);
            }
        }
    }

    /** 已经转就绪的即使同一步后来出错也照样开局，不让它们干等超时释放。 */
    private void launching(String name, LaunchingStep work) {
        List<LaunchSpec> ready = new ArrayList<>();
        step(name, () -> work.run(ready));
        ready.forEach(launcher);
    }

    @Override
    public synchronized void start() {
        if (scheduler != null) {
            return;
        }
        stopping = false;
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("tournament-season-driver").daemon(true).factory());
        scheduler.scheduleWithFixedDelay(() -> liveness.runGuarded(this::tick), INTERVAL_MS, INTERVAL_MS, TimeUnit.MILLISECONDS);
        log.info("[tournament] season driver started, interval {} ms", INTERVAL_MS);
    }

    @Override
    public synchronized void stop() {
        if (scheduler == null) {
            return;
        }
        stopping = true;
        scheduler.shutdownNow();
        try {
            scheduler.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        scheduler = null;
        log.info("[tournament] season driver stopped");
    }

    @Override
    public synchronized boolean isRunning() {
        return scheduler != null;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 100;
    }

    @Override
    public void close() {
        stop();
        liveness.close();
    }
}
