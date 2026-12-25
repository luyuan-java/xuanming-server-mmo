package com.game.match.global;

import com.game.match.global.pb.GlobalFormationRow;

/**
 * 截止作废的判据（与 C++/Go 版 {@code judgeDeadlineAbort} 逐条相同）。截止加宽限只说明「COMPLETE 本该到了」，不说明「不会再来」：
 * match 或它的库停过一阵时，已经正常打完、battle 正在重放提交的局，恢复后会被截止作废抢先，整局奖励丢失。所以先向原执行实例要证据，
 * 证明它没有冻结待提交的终局才作废；判不了时最多再等到硬上限。证据只决定「什么时候作废」，不影响一致性（过了截止房间不会再建）。
 */
public final class DeadlineAbort {
    /** 宽限之后拿不到证据最多再等多久；过了就直接作废，按 {@code deadline_cap} 计数并打 ERROR。必须小于 scene 的续冻上限（15 分钟）。 */
    static final long HARD_CAP_MS = 10 * 60_000L;
    /** 越过硬上限之后第一次看到原实例仍持有房间，再给它多久提交。 */
    static final long HELD_PATIENCE_MS = 2 * 60_000L;
    /** 等证据期间同一局两次取证的间隔，经成局行的 retry_ms 排期，各副本共用。 */
    static final long PROBE_BACKOFF_MS = 30_000L;
    /** 第一次看到原进程已不在之后隔多久复核：比复核间隔多 2 秒，盖住库时钟与本机时钟的差。 */
    static final long GONE_RECHECK_MS = BattleInstanceDeathTracker.MIN_CONFIRM_INTERVAL_MS + 2_000L;
    /** 一次取证（立拒收墓碑加查询）的总期限。 */
    public static final long PROBE_TIMEOUT_MS = 2_000L;
    /**
     * 截止之后过了这么久仍没有终局，巡检记为「超期未作废」：宽限 + 硬上限 + 持有宽限 + 两次排期间隔。超过它说明恢复跟不上积压，
     * 或 match 与它的库长期不可用。
     */
    static final long OVERDUE_MS = GlobalMatchStore.TERMINAL_OUTCOME_GRACE_MS + HARD_CAP_MS + HELD_PATIENCE_MS + 2 * PROBE_BACKOFF_MS;

    /** 从原执行实例取到的证据。 */
    public enum Evidence {
        /** 判不了：连不上、超时、回包认不出，或没装配取证口。 */
        UNDETERMINED,
        /** 原实例仍持有这个房间：过了截止房间还在，说明终局已冻结、正在重放提交。 */
        BATTLE_STILL_HOLDS,
        /** 原实例立了拒收墓碑并确认没有房间，以后也建不了。 */
        NO_ROOM,
        /** 原进程确认已不在（两次相隔不少于 30 秒的观察），房间与待提交的终局只在它的内存里。 */
        INSTANCE_GONE,
        /** 有一次观察说原进程已不在，还在等复核；裁决上等同判不了，只是下次取证排得刚好过得了复核间隔。 */
        INSTANCE_GONE_PENDING
    }

    /** 向原执行实例取一次证。只发 RPC、读节点目录，不碰 SQL、不在事务里调用，自带 {@link #PROBE_TIMEOUT_MS} 期限；可能并发。 */
    @FunctionalInterface
    public interface Probe {
        Evidence evidence(GlobalFormationRow formation);
    }

    /**
     * @param abort       可以写截止作废
     * @param capped      作废是越过硬上限、没有证据
     * @param nextProbeMs 不作废时下次取证的时刻；0 = 不改排期
     */
    record Verdict(boolean abort, boolean capped, long nextProbeMs) {
        static final Verdict KEEP = new Verdict(false, false, 0);
    }

    private DeadlineAbort() {
    }

    /** 过没过截止加终局宽限。 */
    static boolean due(long deadlineMs, long stampMs) {
        return deadlineMs > 0 && stampMs >= deadlineMs && stampMs - deadlineMs >= GlobalMatchStore.TERMINAL_OUTCOME_GRACE_MS;
    }

    /**
     * 全部时间判据都在这里，在成局行的锁内调用。只有「越过硬上限后看到房间还在」会把 retry_ms 排过硬上限，所以 retry_ms 晚于硬上限
     * 就是「持有宽限已经开始」的持久记号，多副本与重启都认得。
     *
     * @param retryAtMs 锁内读到的 retry_ms
     */
    static Verdict judge(long deadlineMs, long stampMs, long retryAtMs, Evidence evidence) {
        if (!due(deadlineMs, stampMs)) {
            return Verdict.KEEP;
        }
        if (evidence == Evidence.NO_ROOM || evidence == Evidence.INSTANCE_GONE) {
            return new Verdict(true, false, 0);
        }
        long capAt = plus(deadlineMs, GlobalMatchStore.TERMINAL_OUTCOME_GRACE_MS + HARD_CAP_MS);
        if (stampMs < capAt) {
            long wait = evidence == Evidence.INSTANCE_GONE_PENDING ? GONE_RECHECK_MS : PROBE_BACKOFF_MS;
            return new Verdict(false, false, Math.min(plus(stampMs, wait), capAt));
        }
        if (retryAtMs > capAt && stampMs < retryAtMs) {
            return Verdict.KEEP;
        }
        if (evidence == Evidence.BATTLE_STILL_HOLDS && retryAtMs <= capAt) {
            return new Verdict(false, false, plus(stampMs, HELD_PATIENCE_MS));
        }
        return new Verdict(true, true, 0);
    }

    private static long plus(long a, long b) {
        return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
    }
}
