package com.game.match.ranked;

import com.game.common.deadline.Deadline;
import com.game.common.workshard.LoopLiveness;
import com.game.match.support.FleetLoops;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * 论剑排位的赛季后台，每 5 秒一拍：并流派增量、换季、给旧季收尾，都见 {@link RankedRollover}。归一个副本做，只为省重复劳动：
 * 换手时两个副本一起跑也不会出错，每一步都在自己的事务里锁住赛季行再复核。不归自己的副本只关自己那几片的旧季排队单。
 */
public final class RankedSeasonDriver implements SmartLifecycle, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RankedSeasonDriver.class);
    private static final long INTERVAL_MS = 5_000;
    /** 每一段各有这么久，互不挤占。 */
    private static final long PART_BUDGET_MS = 10_000;

    @FunctionalInterface
    private interface Part {
        void run(Deadline budget) throws Exception;
    }

    private final RankedRollover rollover;
    private final BooleanSupplier owner;
    private final LoopLiveness liveness;
    private volatile boolean stopping;
    private ScheduledExecutorService scheduler;

    /** @param owner 这一拍归不归本副本 */
    public RankedSeasonDriver(RankedRollover rollover, BooleanSupplier owner, LoopLiveness liveness) {
        this.rollover = rollover;
        this.owner = owner;
        this.liveness = liveness;
    }

    void tick() {
        part("reading the due times", rollover::readDue);
        if (!owner.getAsBoolean()) {
            part("closing the queue of the ended season", rollover::closeEndedQueue);
            return;
        }
        part("merging featured builds", rollover::mergeFeaturedBuilds);
        part("opening the next season", rollover::rollCurrentSeason);
        part("finishing the previous season", rollover::finishPreviousSeasons);
    }

    /** 一段出错只记日志，不挡后面的，下一拍接着来。 */
    private void part(String name, Part work) {
        if (stopping) {
            return;
        }
        try {
            work.run(Deadline.after(PART_BUDGET_MS));
        } catch (Exception e) {
            if (!stopping) {
                log.error("[ranked] {} failed, the next round retries it", name, e);
            }
        }
    }

    @Override
    public synchronized void start() {
        if (scheduler != null || !FleetLoops.runHere(liveness)) {
            return;
        }
        stopping = false;
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("ranked-season-driver").daemon(true).factory());
        scheduler.scheduleWithFixedDelay(() -> liveness.runGuarded(this::tick), INTERVAL_MS, INTERVAL_MS, TimeUnit.MILLISECONDS);
        log.info("[ranked] season driver started, interval {} ms", INTERVAL_MS);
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
        log.info("[ranked] season driver stopped");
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
