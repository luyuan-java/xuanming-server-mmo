package com.game.rank;

import static com.game.rank.RankRewardPolicy.*;
import static com.game.rank.RankRewardPolicy.Result.*;
import static com.game.rank.RankStore.REWARD_ABANDONED;
import static com.game.rank.RankStore.REWARD_DELIVERED;
import static com.game.rank.RankStore.REWARD_PENDING;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.proto.mail.SendMailResponse;
import com.game.table.CommonErrorTip;
import com.game.table.MailErrorTip;
import org.junit.jupiter.api.Test;

/** 取值与 Go {@code go/rank/internal/reward/policy_test.go} 同一张表。 */
class RankRewardPolicyTest {

    private static final long NOW = 1_000_000_000_000L;
    private static final long MINUTE = 60_000L;
    private static final long EXPIRE = NOW + MAIL_WINDOW_MS;
    private static final long CUTOFF = EXPIRE - 24 * 60 * MINUTE;
    private static final long PROBE = EXPIRE + 60 * MINUTE;

    private static void step(Result result, int attempts, long now, int status, long next) {
        assertThat(nextStep(result, attempts, now, EXPIRE)).as("%s 已发 %d 次，时刻 %d", result, attempts, now).isEqualTo(new Step(status, next));
    }

    @Test
    void 已投与收件人已删都是终态() {
        step(DELIVERED, 3, NOW, REWARD_DELIVERED, NOW);
        step(RECIPIENT_GONE, 3, NOW, REWARD_ABANDONED, NOW);
    }

    @Test
    void 结果未知按秒退避_跨过截止点改到核对时刻_永不放弃() {
        step(UNKNOWN, 0, NOW, REWARD_PENDING, NOW + 1_000);
        step(UNKNOWN, 3, NOW, REWARD_PENDING, NOW + 8_000);
        step(UNKNOWN, 10, NOW, REWARD_PENDING, NOW + MINUTE);
        step(UNKNOWN, 10, CUTOFF - MINUTE, REWARD_PENDING, CUTOFF);
        step(UNKNOWN, 10, CUTOFF - MINUTE + 1, REWARD_PENDING, PROBE);
        step(UNKNOWN, 0, CUTOFF + 1, REWARD_PENDING, PROBE);
        step(UNKNOWN, 5, PROBE, REWARD_PENDING, PROBE + 32_000);
        step(UNKNOWN, MAX_ATTEMPTS + 5, PROBE + 1, REWARD_PENDING, PROBE + 1 + MINUTE);
    }

    @Test
    void 明确拒收按分钟退避_最后一次落在截止点_核对时仍拒收才放弃() {
        step(REJECTED, 0, NOW, REWARD_PENDING, NOW + MINUTE);
        step(REJECTED, 5, NOW, REWARD_PENDING, NOW + 32 * MINUTE);
        step(REJECTED, 6, NOW, REWARD_PENDING, NOW + 60 * MINUTE);
        step(REJECTED, 20, CUTOFF - 1_000, REWARD_PENDING, CUTOFF);
        step(REJECTED, 20, CUTOFF, REWARD_PENDING, PROBE);
        step(REJECTED, 0, EXPIRE + 5, REWARD_PENDING, PROBE);
        step(REJECTED, 20, PROBE, REWARD_ABANDONED, PROBE);
        step(REJECTED, MAX_ATTEMPTS - 1, NOW, REWARD_ABANDONED, NOW);
        step(REJECTED, MAX_ATTEMPTS - 2, NOW, REWARD_PENDING, NOW + 60 * MINUTE);
        assertThat(nextStep(REJECTED, 0, NOW, 0)).as("没有过期时刻的坏原件").isEqualTo(new Step(REWARD_ABANDONED, NOW));
    }

    @Test
    void 截止点之后到核对时刻之前不发件() {
        assertThat(sendDeferred(CUTOFF, EXPIRE)).isFalse();
        assertThat(sendDeferred(CUTOFF + 1, EXPIRE)).isTrue();
        assertThat(sendDeferred(PROBE - 1, EXPIRE)).isTrue();
        assertThat(sendDeferred(PROBE, EXPIRE)).isFalse();
    }

    @Test
    void 发件期内的次数到不了上限() {
        long now = NOW;
        int attempts = 0;
        while (now < CUTOFF) now = nextStep(UNKNOWN, attempts++, now, EXPIRE).nextMs();
        assertThat(attempts).isLessThan(MAX_ATTEMPTS);
    }

    private static SendMailResponse answer(int tip, long mailId) {
        var response = SendMailResponse.newBuilder().setMailId(mailId);
        response.getErrorMessageBuilder().setId(tip);
        return response.build();
    }

    @Test
    void 只有邮件号才算已投_故障码与认不出的码都算结果未知() {
        assertThat(classify(answer(0, 9))).isEqualTo(DELIVERED);
        assertThat(classify(answer(CommonErrorTip.common_error.kSuccess_VALUE, 9))).isEqualTo(DELIVERED);
        assertThat(classify(answer(0, 0))).isEqualTo(UNKNOWN);
        assertThat(classify(null)).isEqualTo(UNKNOWN);
        assertThat(classify(answer(CommonErrorTip.common_error.kServiceUnavailable_VALUE, 0))).isEqualTo(UNKNOWN);
        assertThat(classify(answer(999_999, 0))).isEqualTo(UNKNOWN);
        assertThat(classify(answer(MailErrorTip.mail_error.kMailRecipientBoxFull_VALUE, 0))).isEqualTo(REJECTED);
        assertThat(classify(answer(MailErrorTip.mail_error.kMailRequestConflict_VALUE, 0))).isEqualTo(REJECTED);
        assertThat(classify(answer(CommonErrorTip.common_error.kInvalidParameter_VALUE, 0))).isEqualTo(REJECTED);
        assertThat(classify(answer(MailErrorTip.mail_error.kMailRecipientDeleted_VALUE, 0))).isEqualTo(RECIPIENT_GONE);
    }
}
