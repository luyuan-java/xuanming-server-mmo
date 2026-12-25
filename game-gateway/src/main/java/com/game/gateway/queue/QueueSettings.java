package com.game.gateway.queue;

import java.time.Duration;

/**
 * 登录排队配置（{@code game.gateway.queue.*}，同基线 login.yaml 的 Queue 段）。缺省关闭（同基线 Enabled=false）：
 * 关闭时 assign-gate 直接分配、{@code queue_token} 照收不用，{@code /api/queue-status} 一律 410。
 *
 * @param enabled            打开排队
 * @param entryTtl           排队条目空闲多久算过期（基线 QueueEntryTTL 1 h）；1 s 到 {@link QueueTokens#MAX_AGE} 之间，再长也是令牌先过期
 * @param admitTtl           放行有效期：放行后多久内来取；也是占位存活时长（基线 AdmitTTL 60 s）；不足 1 ms 会取整成 0，Redis 拒绝写放行槽
 * @param retryAfterMs       排队应答建议的轮询间隔（基线 DefaultRetryAfterMs 2000），排在后面的按名次拉长
 * @param softCapMultiplier  区服容量为 0 时的软上限倍数（基线 SoftCapMultiplier 1.5）
 * @param dispatchInterval   放行循环间隔（基线 DispatchInterval 1 s）
 * @param maxQueueLength     单区队列长度上限（缺省 1,000,000，0 = 不设上限；满时回 100 ratelimit 30~40s 不入队）
 * @param maxDispatchPerTick 单区每拍放行上限（缺省 2,000）
 */
public record QueueSettings(boolean enabled, Duration entryTtl, Duration admitTtl, Long retryAfterMs,
                            Double softCapMultiplier, Duration dispatchInterval,
                            Integer maxQueueLength, Integer maxDispatchPerTick) {

    public static final int DEFAULT_MAX_QUEUE_LENGTH = 1_000_000;
    public static final int DEFAULT_MAX_DISPATCH_PER_TICK = 2_000;

    public QueueSettings {
        entryTtl = entryTtl == null ? Duration.ofHours(1) : entryTtl;
        admitTtl = admitTtl == null ? Duration.ofSeconds(60) : admitTtl;
        retryAfterMs = retryAfterMs == null ? 2000L : retryAfterMs;
        softCapMultiplier = softCapMultiplier == null ? 1.5 : softCapMultiplier;
        dispatchInterval = dispatchInterval == null ? Duration.ofSeconds(1) : dispatchInterval;
        maxQueueLength = maxQueueLength == null ? DEFAULT_MAX_QUEUE_LENGTH : maxQueueLength;
        maxDispatchPerTick = maxDispatchPerTick == null ? DEFAULT_MAX_DISPATCH_PER_TICK : maxDispatchPerTick;
        if (entryTtl.toSeconds() < 1 || entryTtl.compareTo(QueueTokens.MAX_AGE) > 0 || admitTtl.toMillis() < 1
                || dispatchInterval.isNegative() || dispatchInterval.isZero() || retryAfterMs <= 0
                || maxQueueLength < 0 || maxDispatchPerTick <= 0) {
            throw new IllegalArgumentException("game.gateway.queue: entry-ttl must be within [1s, " + QueueTokens.MAX_AGE
                    + "], admit-ttl at least 1ms, dispatch-interval, retry-after-ms and max-dispatch-per-tick positive,"
                    + " max-queue-length not negative");
        }
    }

    public static QueueSettings disabled() {
        return new QueueSettings(false, null, null, null, null, null, null, null);
    }
}
