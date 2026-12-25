package com.game.common.id;

import java.util.function.LongSupplier;

/**
 * 雪花 ID：原值 {@code [符号 1][毫秒时间 41][worker 10][序号 12]} 决定唯一性，发出去之前再经 {@link #mix} 一一打散到 [0, 2^63)。
 *
 * <p><b>为什么打散</b>：原值按时间递增，当主键用时新行都挤在索引末尾一个 Region；而且平时一毫秒发不到一个号、序号恒为 0，
 * {@code id % 64} 全是 0，后台的 64 个分工片（{@code WorkShard}）与表的 64 个哈希分区都只用到第 0 个，加机器也没用。
 * 打散之后两样都均匀。代价是号的大小不再代表先后：要按先后排的地方一律用时间列。打散是公开算法，不能拿「号猜不到」做权限判断。
 *
 * <p>Java 版只在一种节点类型里产生同一种 ID（例如 player_id 只由 login 产生），worker 由节点号租约给出，
 * 这样 worker 不会在不同节点类型间撞号（mmorpg AGENTS.md §7.1 的同一条不变量）。
 *
 * <p>时钟回拨：回拨不超过 {@link #MAX_BACKWARD_MS} 时自旋等待追平；超过即抛异常，宁可失败也不发重复号。
 * 线程安全（{@code synchronized}，发号不在热路径上）。
 */
public final class Snowflake {

    /** 2026-01-01T00:00:00Z，毫秒。 */
    public static final long DEFAULT_EPOCH_MS = 1767225600000L;
    public static final int WORKER_BITS = 10;
    public static final int SEQUENCE_BITS = 12;
    public static final int MAX_WORKER = (1 << WORKER_BITS) - 1;
    static final long MAX_BACKWARD_MS = 5;

    private static final long SEQUENCE_MASK = (1L << SEQUENCE_BITS) - 1;

    private final long epochMs;
    private final long workerId;
    private final LongSupplier clockMs;
    private long lastMs = -1;
    private long sequence;

    public Snowflake(int workerId, long epochMs, LongSupplier clockMs) {
        if (workerId < 0 || workerId > MAX_WORKER) {
            throw new IllegalArgumentException("worker 超出 [0, " + MAX_WORKER + "]: " + workerId);
        }
        this.workerId = workerId;
        this.epochMs = epochMs;
        this.clockMs = clockMs;
    }

    public Snowflake(int workerId) {
        this(workerId, DEFAULT_EPOCH_MS, System::currentTimeMillis);
    }

    public synchronized long nextId() {
        long now = clockMs.getAsLong();
        if (now < lastMs) {
            long behind = lastMs - now;
            if (behind > MAX_BACKWARD_MS) {
                throw new IllegalStateException("时钟回拨 " + behind + "ms，拒绝发号");
            }
            while (now < lastMs) {
                Thread.onSpinWait();
                now = clockMs.getAsLong();
            }
        }
        if (now == lastMs) {
            sequence = (sequence + 1) & SEQUENCE_MASK;
            if (sequence == 0) {
                while (now <= lastMs) {
                    Thread.onSpinWait();
                    now = clockMs.getAsLong();
                }
            }
        } else {
            sequence = 0;
        }
        lastMs = now;
        long elapsed = now - epochMs;
        if (elapsed < 0) {
            throw new IllegalStateException("当前时间早于雪花纪元");
        }
        return mix((elapsed << (WORKER_BITS + SEQUENCE_BITS)) | (workerId << SEQUENCE_BITS) | sequence);
    }

    /** 发出这个号的 worker（排查撞号、核对租约用）。 */
    public static int workerOf(long id) {
        return (int) ((unmix(id) >>> SEQUENCE_BITS) & MAX_WORKER);
    }

    // ---- 打散：与 C++ / Go 的 MixID 同一个函数（SplitMix64 的混合步骤收窄到 63 位），固定样例见 SnowflakeTest。
    // 发出第一个正式号以后不能再改：同一个原值会算出别的号，可能撞上已经发过的（docs/design/launch-irreversible-parameters.md）----

    private static final long MIX_MASK = Long.MAX_VALUE;
    private static final long MIX_C1 = 0xbf58476d1ce4e5b9L;
    private static final long MIX_C2 = 0x94d049bb133111ebL;
    /** 上面两个乘数模 2^63 的乘法逆元。 */
    private static final long MIX_C1_INVERSE = 0x16de1b173f119089L;
    private static final long MIX_C2_INVERSE = 0x319642b2d24d8ec3L;

    /** 每一步都可逆，所以是 [0, 2^63) 上的一一对应：不同的原值必得不同的号，0 只对应 0。 */
    public static long mix(long raw) {
        long x = raw & MIX_MASK;
        x ^= x >>> 30;
        x = (x * MIX_C1) & MIX_MASK;
        x ^= x >>> 27;
        x = (x * MIX_C2) & MIX_MASK;
        return x ^ (x >>> 31);
    }

    /** {@link #mix} 的逆函数。 */
    static long unmix(long id) {
        long x = invertXorShift(id & MIX_MASK, 31);
        x = invertXorShift((x * MIX_C2_INVERSE) & MIX_MASK, 27);
        return invertXorShift((x * MIX_C1_INVERSE) & MIX_MASK, 30);
    }

    /** 求 {@code y = x ^ (x >>> k)} 的 x：每轮多还原 k 位。 */
    private static long invertXorShift(long y, int k) {
        long x = y;
        for (int known = k; known < 63; known += k) {
            x = y ^ (x >>> k);
        }
        return x;
    }
}
