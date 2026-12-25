package com.game.audit.lag;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/** 单个固定消费目标的线程安全观测；失败不把旧值包装成新鲜零，缺口证据在本进程内保留。 */
public final class GroupProbeState {
    public enum Status { OK, NO_COMMIT_HISTORY, RETENTION_GAP, UNKNOWN, STALE, STOPPED }

    public record View(GroupOffsetSnapshot.Target target, Status status, String reason, double ageSeconds,
                       long lastAttemptMillis, long lastSuccessMillis, GroupOffsetSnapshot lastSample,
                       GroupOffsetSnapshot lastGapEvidence, long gapHighWater) {
        public boolean fresh() {
            return status == Status.OK || status == Status.NO_COMMIT_HISTORY || status == Status.RETENTION_GAP;
        }
        public double lag() { return fresh() ? lastSample.lag() : Double.NaN; }
        public double maxPartitionLag() { return fresh() ? lastSample.maxPartitionLag() : Double.NaN; }
        public double retentionGap() {
            return fresh() && lastSample.uncommittedPartitions() == 0 ? lastSample.retentionGap() : Double.NaN;
        }
        /** 已有提交历史的分区上确认的下界；其他分区缺历史时也不能隐藏这个风险。 */
        public double confirmedGapLowerBound() { return fresh() ? lastSample.retentionGap() : Double.NaN; }
        public double uncommittedPartitions() { return fresh() ? lastSample.uncommittedPartitions() : Double.NaN; }
    }

    /** 有积压的分区最近一次看到已提交位点变化（或第一次看到这段积压）时的位点与时刻。 */
    private record StallMark(long committed, long sinceNanos) {}

    private final GroupOffsetSnapshot.Target target;
    private final Map<Integer, StallMark> stalls = new HashMap<>();
    private long stallNanos;
    private final long staleNanos;
    private final LongSupplier nanos;
    private GroupOffsetSnapshot lastSample;
    private GroupOffsetSnapshot lastGap;
    private String pinnedTopicId;
    private String reason = "NOT_OBSERVED";
    private boolean stopped;
    private long attemptedMillis;
    private long succeededMillis;
    private long succeededNanos;
    private long highWater;

    public GroupProbeState(GroupOffsetSnapshot.Target target, Duration staleAfter, LongSupplier nanos) {
        this.target = Objects.requireNonNull(target, "target");
        this.staleNanos = staleAfter.toNanos();
        this.nanos = Objects.requireNonNull(nanos, "nanos");
    }

    public synchronized void started() { stopped = false; reason = "NOT_OBSERVED"; }
    public synchronized void stopped() { stopped = true; }

    /** 返回 false 表示同代 topic 身份已改变，本进程不自动接受重建的 topic。 */
    public synchronized boolean succeeded(GroupOffsetSnapshot sample, long startedNanos, long nowMillis) {
        if (!target.equals(sample.target())) throw new IllegalArgumentException("the probe returned another target");
        attemptedMillis = nowMillis;
        if (pinnedTopicId != null && !pinnedTopicId.equals(sample.topicId())) {
            reason = ProbeFailure.Reason.TOPIC_CHANGED.name();
            return false;
        }
        pinnedTopicId = sample.topicId();
        lastSample = sample;
        succeededMillis = nowMillis;
        // 新鲜度从读取开始算；网络慢不能让前面读到的旧位点获得一个新的完整 freshness 窗口。
        succeededNanos = startedNanos;
        stallNanos = observeStall(sample.partitions(), startedNanos);
        reason = null;
        if (sample.retentionGap() > 0) {
            lastGap = sample;
            highWater = Math.max(highWater, sample.retentionGap());
        }
        return true;
    }

    /**
     * 有积压的分区里，已提交位点最久多长时间没动（同 Go {@code kafkautil.CommitStall}）：位点一动、或积压清零，那个分区从头计。
     * 按分区算：只有一个分区卡住、其余照常前进时，合计积压看不出来。分区数是目标的一部分，不会有分区中途消失。
     */
    private long observeStall(List<GroupOffsetSnapshot.Partition> partitions, long nowNanos) {
        long longest = 0;
        for (var p : partitions) {
            if (p.lag() == 0) {
                stalls.remove(p.partition());
                continue;
            }
            long committed = p.committed() == null ? -1 : p.committed();
            StallMark mark = stalls.get(p.partition());
            if (mark == null || mark.committed() != committed) {
                mark = new StallMark(committed, nowNanos);
                stalls.put(p.partition(), mark);
            }
            longest = Math.max(longest, nowNanos - mark.sinceNanos());
        }
        return longest;
    }

    /** 见 {@link #observeStall}；观测失效时 NaN。 */
    public synchronized double commitStallSeconds() {
        return view().fresh() ? stallNanos / 1_000_000_000.0 : Double.NaN;
    }

    public synchronized void failed(ProbeFailure.Reason failure, long nowMillis) {
        attemptedMillis = nowMillis;
        reason = failure.name();
    }

    public synchronized View view() {
        double age = Double.NaN;
        boolean stale = false;
        if (lastSample != null) {
            long elapsed = nanos.getAsLong() - succeededNanos;
            stale = elapsed < 0 || elapsed >= staleNanos;
            age = elapsed < 0 ? Double.POSITIVE_INFINITY : elapsed / 1_000_000_000.0;
        }
        Status status;
        if (stopped) status = Status.STOPPED;
        else if (reason != null) status = Status.UNKNOWN;
        else if (stale) status = Status.STALE;
        else if (lastSample.retentionGap() > 0) status = Status.RETENTION_GAP;
        else if (lastSample.uncommittedPartitions() > 0) status = Status.NO_COMMIT_HISTORY;
        else status = Status.OK;
        return new View(target, status, reason, age, attemptedMillis, succeededMillis, lastSample, lastGap, highWater);
    }
}
