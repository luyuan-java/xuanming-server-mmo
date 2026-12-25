package com.game.rank;

import com.game.proto.mail.SendMailResponse;
import com.game.table.CommonErrorTip;
import com.game.table.MailErrorTip;
import com.game.table.tip.TipFaults;

/**
 * 榜奖邮件什么时候发、发完之后怎么走。只计算，不读时钟、不做 I/O（docs/design/leaderboard.md，同 Go 的 {@code reward/policy.go}）。
 *
 * <p>邮件只拒已经过期的信：过期前几分钟发出的那封玩家领不到，却会被记成已投，奖励就静默丢了。所以发出时至少要剩
 * {@link #MIN_CLAIM_MS} 可领，截止点 = 过期时刻 − 24 小时，截止点那一刻（含）还能发，过了就不再发新信。
 *
 * <p>过了截止点也不能直接放弃：之前那次可能已经写了邮件（结果未知，或领了租约的副本发出后崩溃，行上不留痕迹），
 * 这时记成放弃，人工补发就会重复发奖。所以一律推迟到过期后 1 小时，用原请求再问一次邮件：它对同一请求只会回原邮件，
 * 或明确拒收（确认没有这封信），不会新建。拒收才放弃，于是「放弃」一定是邮件确认过没有这封信（次数到顶除外）。
 * 晚 1 小时是因为邮件按自己的时钟判过期，要盖住两边的时钟偏差。
 */
final class RankRewardPolicy {
    private static final long DAY_MS = 86_400_000L;
    /** 封榜到奖励邮件过期的时长，等于个人邮件的最长有效期。 */
    static final long MAIL_WINDOW_MS = 30 * DAY_MS;
    /** 邮件发出时至少要剩的可领时长：一天，每天上线一次的玩家也来得及领。 */
    static final long MIN_CLAIM_MS = DAY_MS;
    private static final long PROBE_DELAY_MS = 3_600_000L;
    /**
     * 尝试次数的上限，只兜时钟或数据异常，只在明确拒收时看。必须大于发件期里可能的最多次数，否则会先于截止点放弃还能领的奖励：
     * 发件期 29 天，全程按结果未知最快的节奏重投约 41765 次。
     */
    static final int MAX_ATTEMPTS = 50_000;

    /** 一次投递的结果类别。 */
    enum Result {
        /** 邮件回了邮件号（含判重回原邮件）。 */
        DELIVERED,
        /** 没有应答、成功码却没有邮件号、故障码或码表外的码：邮件可能已经写了，不能据此放弃。 */
        UNKNOWN,
        /** 邮件明确拒收，或封榜原件损坏没有发出。 */
        REJECTED,
        /** 收件人的角色已删除：再投也没有人收，直接放弃，不是故障。 */
        RECIPIENT_GONE
    }

    /** 奖励行的新状态与下次尝试时刻。 */
    record Step(int status, long nextMs) {}

    private RankRewardPolicy() {}

    /** 还能发件的最后时刻（含）：此刻发出的邮件恰好剩 {@link #MIN_CLAIM_MS} 可领。 */
    static long sendCutoffMs(long expireMs) {
        return Math.max(0, expireMs - MIN_CLAIM_MS);
    }

    /** 过期后用原请求核对的时刻。 */
    static long probeMs(long expireMs) {
        return expireMs + PROBE_DELAY_MS;
    }

    /** 截止点之后、核对时刻之前不发件。 */
    static boolean sendDeferred(long nowMs, long expireMs) {
        return nowMs > sendCutoffMs(expireMs) && nowMs < probeMs(expireMs);
    }

    /** @param response 没有拿到应答时为 null */
    static Result classify(SendMailResponse response) {
        if (response == null)
            return Result.UNKNOWN;
        int tip = response.getErrorMessage().getId();
        if (tip == CommonErrorTip.common_error.kCommon_errorOK_VALUE || tip == CommonErrorTip.common_error.kSuccess_VALUE)
            return response.getMailId() == 0 ? Result.UNKNOWN : Result.DELIVERED;
        if (tip == MailErrorTip.mail_error.kMailRecipientDeleted_VALUE)
            return Result.RECIPIENT_GONE;
        boolean known = MailErrorTip.mail_error.forNumber(tip) != null || CommonErrorTip.common_error.forNumber(tip) != null;
        return known && !TipFaults.isFault(tip) ? Result.REJECTED : Result.UNKNOWN;
    }

    /**
     * @param attempts 此前发过几次
     * @param expireMs 封榜时写定的过期时刻；0（坏原件）没有可投的时候，拒收就直接放弃
     */
    static Step nextStep(Result result, int attempts, long nowMs, long expireMs) {
        long cutoff = sendCutoffMs(expireMs), probe = probeMs(expireMs);
        return switch (result) {
            case DELIVERED -> new Step(RankStore.REWARD_DELIVERED, nowMs);
            case RECIPIENT_GONE -> new Step(RankStore.REWARD_ABANDONED, nowMs);
            case UNKNOWN -> {
                // 不因过期或次数放弃：那会把可能已到账的奖励记成没发；过期后邮件只会回原邮件或明确拒收，重投必然收敛
                long next = nowMs + backoff(attempts, 1_000, 60_000);
                yield new Step(RankStore.REWARD_PENDING, next > cutoff && next < probe ? probe : next);
            }
            case REJECTED -> {
                if (nowMs >= probe || attempts + 1 >= MAX_ATTEMPTS)
                    yield new Step(RankStore.REWARD_ABANDONED, nowMs);
                if (nowMs >= cutoff)
                    yield new Step(RankStore.REWARD_PENDING, probe);
                // 收件箱满要等玩家腾地方，所以按分钟退避；最后一次落在截止点上
                yield new Step(RankStore.REWARD_PENDING, Math.min(nowMs + backoff(attempts, 60_000, 3_600_000), cutoff));
            }
        };
    }

    /** 按已发次数翻倍，最多翻 6 次再封顶。 */
    static long backoff(int attempts, long baseMs, long ceilingMs) {
        return Math.min(baseMs << Math.min(attempts, 6), ceilingMs);
    }
}
