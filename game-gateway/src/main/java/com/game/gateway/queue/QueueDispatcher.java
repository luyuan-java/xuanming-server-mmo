package com.game.gateway.queue;

import com.game.api.proto.GateNodeInfo;
import com.game.discovery.gate.GateInflight;
import com.game.discovery.gate.GatePicker;
import com.game.discovery.gate.GateSource;
import com.game.gateway.store.ZoneManualStatus;
import com.game.gateway.store.ZoneRow;
import com.game.gateway.zone.ZoneDirectory;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 排队放行循环（同 mmorpg loginqueue.Dispatcher）：只有拿到选主锁的那一个 game-gateway 放行；每轮对每个开放、队列非空的区
 * 算预算（{@link QueueCapacity}，容量 − 在线），按 {@link #CHUNK} 个一段调 {@link LoginQueue#dispatch}——移出队列与放行在同一段 Lua 里，
 * 空位（预算 − 未过期占位）也在脚本里算，直到队列空或空位用完；一段全是死条目（客户端早走了）时接着看下一段。
 *
 * <p>与基线不同：基线一轮里每个人都按同一份 gate 目录挑「人数最少」的那台，整批都落到同一个 gate（人数每 5 s 才发布一次，
 * 接下来几轮也一样）；这里按段挑 gate，挑的时候把这一轮已分给它的人数算进去，一轮的放行摊在各 gate 上。
 *
 * <p>{@link #tick()} 由单个调度线程每秒调用（选主锁是 Redisson 的 RLock，归属于拿锁的线程，所以拿锁 / 放锁都在这个线程上）。
 */
public final class QueueDispatcher {

    private static final Logger log = LoggerFactory.getLogger(QueueDispatcher.class);

    /** 一段放行的人数：一段一次 Lua、落到同一个 gate。 */
    static final int CHUNK = 50;

    /** 选主。 */
    public interface Leadership {
        /** 当前线程持有（或刚拿到）锁为 true。 */
        boolean holdOrAcquire();

        /** 锁还是自己的就放掉，否则什么都不做。没当上主也会被调到：取锁报错时锁可能已经写进去了，见 {@link #stop()}。 */
        void release();
    }

    private final LoginQueue queue;
    private final QueueCapacity capacity;
    private final ZoneDirectory zones;
    private final GateSource gates;
    private final Leadership leadership;
    private final LongConsumer onAdmit;
    private final GateInflight inflight;
    private final int maxDispatchPerTick;
    private volatile boolean leader;
    /** 停服开始（{@link #quiesce()}）：不再竞选，在途的一轮尽快收手。 */
    private volatile boolean quiesced;

    /** @param onAdmit 每段放行后以放行人数调用（计数） */
    public QueueDispatcher(LoginQueue queue, QueueCapacity capacity, ZoneDirectory zones, GateSource gates,
                           Leadership leadership, LongConsumer onAdmit) {
        this(queue, capacity, zones, gates, leadership, onAdmit, null, QueueSettings.DEFAULT_MAX_DISPATCH_PER_TICK);
    }

    public QueueDispatcher(LoginQueue queue, QueueCapacity capacity, ZoneDirectory zones, GateSource gates,
                           Leadership leadership, LongConsumer onAdmit, GateInflight inflight) {
        this(queue, capacity, zones, gates, leadership, onAdmit, inflight, QueueSettings.DEFAULT_MAX_DISPATCH_PER_TICK);
    }

    public QueueDispatcher(LoginQueue queue, QueueCapacity capacity, ZoneDirectory zones, GateSource gates,
                           Leadership leadership, LongConsumer onAdmit, GateInflight inflight, int maxDispatchPerTick) {
        this.queue = queue;
        this.capacity = capacity;
        this.zones = zones;
        this.gates = gates;
        this.leadership = leadership;
        this.onAdmit = onAdmit;
        this.inflight = inflight;
        this.maxDispatchPerTick = Math.max(1, maxDispatchPerTick);
    }

    /**
     * 一轮。不是主就什么都不做；任何异常只记日志（下一秒照常）。连 {@link Error} 也接住：从调度任务里抛出去会让
     * {@code scheduleWithFixedDelay} 悄悄停掉后续每一轮，而 Redisson 看门狗还在续选主锁——别的副本永远接不了手，全部区的排队停摆。
     */
    public void tick() {
        if (quiesced) {
            return;
        }
        try {
            boolean nowLeader = false;
            try {
                nowLeader = leadership.holdOrAcquire();
            } finally {
                // 锁查不到也算不是：这一轮没有放行，读数不能还停在上一轮的「是」
                if (nowLeader != leader) {
                    log.info(nowLeader ? "became the login queue dispatcher" : "no longer the login queue dispatcher");
                    leader = nowLeader;
                }
            }
            if (nowLeader) {
                dispatchOnce();
            }
        } catch (RuntimeException e) {
            log.warn("排队放行这一轮出错，下一秒照常: {}", e.toString());
        } catch (Throwable t) {
            log.error("排队放行这一轮出现严重错误，下一秒照常", t);
        }
    }

    /** 停服第一步，任何线程都可以调：从此不再竞选，正在跑的一轮放完手上这一段就收手，好让 {@link #stop()} 尽快轮到。 */
    public void quiesce() {
        quiesced = true;
    }

    /**
     * 停服第二步，在放行线程上调：放掉选主锁，别的副本立即接手（不放要等约一个锁 TTL）。不看自己是不是主——上一次取锁没收到应答时，
     * 锁可能已经写进去了，自己却没当上主。
     */
    public void stop() {
        quiesced = true;
        try {
            leadership.release();
        } catch (RuntimeException e) {
            log.warn("releasing the queue dispatcher lock failed, it expires with its TTL: {}", e.toString());
        }
        leader = false;
    }

    void dispatchOnce() {
        for (ZoneRow zone : zones.zones()) {
            if (quiesced) {
                return;
            }
            if (zone.status() != ZoneManualStatus.OPEN) {
                continue;
            }
            try {
                dispatchZone(zone);
            } catch (RuntimeException e) {
                log.warn("排队放行出错 zone={}: {}", zone.zoneId(), e.toString());
            }
        }
    }

    private void dispatchZone(ZoneRow zone) {
        int zoneId = zone.zoneId();
        long queued = queue.queueLength(zoneId);
        if (queued == 0) {
            return;
        }
        List<GateNodeInfo> candidates = gates.listGates(zoneId);
        List<GateNodeInfo> eligible = GatePicker.eligible(zoneId, candidates);
        if (eligible.isEmpty()) {
            log.warn("排队中的区没有可放行的 gate zone={} 排队={}", zoneId, queued);
            return;
        }
        long budget = capacity.budget(zone, candidates);
        if (budget <= 0) {
            return;
        }
        // 这一轮已分给各 gate 的人数 + 本进程 20s 窗口内前几拍/快速通道在途票（避免跨拍堆到同一台）
        Map<Integer, Integer> inflightSnapshot = inflight == null ? Map.of() : inflight.snapshot();
        Map<Integer, Long> assigned = new HashMap<>();
        Comparator<GateNodeInfo> load = Comparator
                .comparingLong((GateNodeInfo g) -> Integer.toUnsignedLong(g.getPlayerCount())
                        + inflightSnapshot.getOrDefault(g.getNodeId(), 0)
                        + assigned.getOrDefault(g.getNodeId(), 0L))
                .thenComparingLong(g -> Integer.toUnsignedLong(g.getNodeId()));
        int admitted = 0;
        int expired = 0;
        // 单区单拍封顶 maxDispatchPerTick（缺省 2000），避免大空位一拍瞬时洪峰打爆 gate
        long chunks = queued / CHUNK + 1;
        for (long i = 0; i < chunks && admitted < maxDispatchPerTick && !quiesced; i++) {
            int batch = Math.min(CHUNK, maxDispatchPerTick - admitted);
            GateNodeInfo gate = eligible.stream().min(load).orElseThrow();
            LoginQueue.Dispatched d = queue.dispatch(zoneId, budget, batch, gate);
            admitted += d.admitted();
            expired += d.expired();
            if (d.admitted() > 0) {
                assigned.merge(gate.getNodeId(), (long) d.admitted(), Long::sum);
                if (inflight != null) {
                    inflight.record(gate.getNodeId(), d.admitted());
                }
                onAdmit.accept(d.admitted());
            }
            if (d.popped() < batch) {
                break;
            }
        }
        if (admitted > 0 || expired > 0) {
            log.info("排队放行 zone={} 放行={} 丢弃过期={} 预算={} 排队={} 分到 gate={}", zoneId, admitted, expired, budget, queued,
                    assigned);
        }
    }

    /** 最近一轮拿着选主锁（放行者读数用）。 */
    boolean isLeader() {
        return leader;
    }
}
