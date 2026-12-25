package com.game.rank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.game.api.MailAdminService;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.proto.mail.MailAttachments;
import com.game.proto.mail.MailCurrency;
import com.game.proto.mail.SendMailRequest;
import com.game.proto.mail.SendMailResponse;
import com.game.table.CommonErrorTip;
import com.game.table.MailErrorTip;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 榜奖从到期到邮件的整段路（H2 上的真实 SQL，邮件服务是替身）：什么时候发、发几次、什么时候放弃。 */
class RankRewardWorkerTest {

    private static final String SECRET = "rank-test-secret-0123456789abcdef0123456789";
    private static final long MINUTE = 60_000L, HOUR = 60 * MINUTE, DAY = 24 * HOUR;
    private static final byte[] GOOD = MailAttachments.newBuilder().addCurrencies(MailCurrency.newBuilder().setAmount(100)).build().toByteArray();
    private static final byte[] BROKEN = {(byte) 0xFF, (byte) 0xFF};

    private final RankH2 db = new RankH2();
    private final long sealed = db.clock.get();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final MailAdminService mail = mock(MailAdminService.class);
    private final RankRewardWorker worker = new RankRewardWorker(db.store, SECRET, meters, mail, db.clock::get);
    /** 每次发件离封榜多久，以及载荷摘要。 */
    private final List<Long> sentAt = new ArrayList<>();
    private final List<String> payloads = new ArrayList<>();

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    private void reward(long id, byte[] attachments, int attempts, long expireMs) throws SQLException {
        db.update("INSERT INTO rank_mail_reward (reward_id,settlement_id,player_id,`rank`,attachments,status,mail_id,next_attempt_ms,"
                        + "lease_until_ms,lease_token,attempts,created_ms,updated_ms,expire_ms) VALUES (?,50,?,1,?,1,0,?,0,0,?,?,?,?)",
                id, 7000 + id, attachments, sealed, attempts, sealed, sealed, expireMs);
    }

    private String state(long id) throws SQLException {
        return db.rows("SELECT status,mail_id,attempts FROM rank_mail_reward WHERE reward_id=?", id).getFirst();
    }

    private static CompletableFuture<SendMailResponse> answer(int tip, long mailId) {
        var response = SendMailResponse.newBuilder().setMailId(mailId);
        response.getErrorMessageBuilder().setId(tip);
        return CompletableFuture.completedFuture(response.build());
    }

    /** 邮件依次这样回，最后一种一直重复。 */
    @SafeVarargs
    private void mailAnswers(CompletableFuture<SendMailResponse>... answers) {
        when(mail.sendPersonalMail(any())).thenAnswer(call -> {
            SendMailRequest request = call.getArgument(0);
            var answered = answers[Math.min(sentAt.size(), answers.length - 1)];
            sentAt.add(db.clock.get() - sealed);
            payloads.add(ServiceCallSignatures.digest(request));
            return answered;
        });
    }

    /** 每次把时钟拨到下一条到期的时刻跑一轮，直到没有待投的榜奖。 */
    private void runUntilSettled() throws SQLException {
        for (int round = 0; round < 50; round++) {
            long next = db.count("SELECT COALESCE(MIN(next_attempt_ms),0) FROM rank_mail_reward WHERE status=1");
            if (next == 0)
                return;
            db.clock.set(Math.max(db.clock.get(), next));
            worker.tick();
        }
        throw new AssertionError("the reward never settled: " + sentAt);
    }

    private double dispatched(RankRewardWorker.Dispatch outcome) {
        return meters.get("game.rank.reward.dispatch").tag("outcome", outcome.name().toLowerCase(java.util.Locale.ROOT)).counter().count();
    }

    private double dueDelay() {
        return meters.get("game.rank.reward.due.delay").gauge().value();
    }

    @Test
    void 收件箱一直满_退避重试到截止点_过期后再问一次仍拒收才放弃() throws Exception {
        reward(701, GOOD, 0, sealed + 180 * MINUTE + DAY);
        mailAnswers(answer(MailErrorTip.mail_error.kMailRecipientBoxFull_VALUE, 0));
        runUntilSettled();
        assertThat(sentAt.stream().map(at -> at / MINUTE)).containsExactly(0L, 1L, 3L, 7L, 15L, 31L, 63L, 123L, 180L, 180L + 24 * 60 + 60);
        assertThat(payloads).as("每次重投的载荷完全相同").hasSize(10).containsOnly(payloads.getFirst());
        assertThat(state(701)).isEqualTo("3,0,10");
        assertThat(dispatched(RankRewardWorker.Dispatch.REJECTED)).isEqualTo(9);
        assertThat(dispatched(RankRewardWorker.Dispatch.ABANDONED)).isEqualTo(1);

        db.clock.addAndGet(30 * DAY);
        worker.tick();
        assertThat(sentAt).as("放弃之后不再投").hasSize(10);
    }

    @Test
    void 结果未知_截止点到核对时刻之间不发_过期后邮件回原信就记已投() throws Exception {
        reward(701, GOOD, 10, sealed + DAY + 30_000);
        mailAnswers(CompletableFuture.failedFuture(new TimeoutException("reply lost")), answer(0, 600));
        runUntilSettled();
        assertThat(sentAt).containsExactly(0L, DAY + 30_000 + HOUR);
        assertThat(state(701)).isEqualTo("2,600,12");
        assertThat(dispatched(RankRewardWorker.Dispatch.UNKNOWN)).isEqualTo(1);
        assertThat(dispatched(RankRewardWorker.Dispatch.DELIVERED)).isEqualTo(1);
    }

    @Test
    void 过了截止点才领到_不发件也不算一次_过期后核对() throws Exception {
        long expire = sealed + DAY - 1;
        reward(701, GOOD, 3, expire);
        mailAnswers(answer(CommonErrorTip.common_error.kInvalidParameter_VALUE, 0));
        worker.tick();
        assertThat(sentAt).isEmpty();
        assertThat(db.rows("SELECT status,attempts,next_attempt_ms FROM rank_mail_reward")).containsExactly("1,3," + (expire + HOUR));
        runUntilSettled();
        assertThat(sentAt).containsExactly(expire + HOUR - sealed);
        assertThat(state(701)).isEqualTo("3,0,4");
    }

    @Test
    void 拒收次数到顶就放弃_结果未知不因次数放弃() throws Exception {
        reward(701, GOOD, RankRewardPolicy.MAX_ATTEMPTS - 1, sealed + 30 * DAY);
        mailAnswers(answer(MailErrorTip.mail_error.kMailRecipientBoxFull_VALUE, 0), answer(CommonErrorTip.common_error.kServiceUnavailable_VALUE, 0));
        worker.tick();
        assertThat(state(701)).isEqualTo("3,0," + RankRewardPolicy.MAX_ATTEMPTS);
        reward(702, GOOD, RankRewardPolicy.MAX_ATTEMPTS + 1, sealed + 30 * DAY);
        worker.tick();
        assertThat(state(702)).isEqualTo("1,0," + (RankRewardPolicy.MAX_ATTEMPTS + 2));
    }

    @Test
    void 收件人已删直接放弃() throws Exception {
        reward(701, GOOD, 0, sealed + 30 * DAY);
        mailAnswers(answer(MailErrorTip.mail_error.kMailRecipientDeleted_VALUE, 0));
        worker.tick();
        assertThat(state(701)).isEqualTo("3,0,1");
    }

    @Test
    void 封榜原件坏了从不发件_附件坏的留到过期后才放弃() throws Exception {
        reward(701, GOOD, 0, 0);
        worker.tick();
        assertThat(state(701)).as("没有过期时刻").isEqualTo("3,0,1");
        reward(702, BROKEN, 0, sealed + 2 * DAY);
        worker.tick();
        assertThat(db.rows("SELECT status,attempts,next_attempt_ms FROM rank_mail_reward WHERE reward_id=702"))
                .containsExactly("1,1," + (sealed + MINUTE));
        assertThat(dispatched(RankRewardWorker.Dispatch.INVALID)).isEqualTo(1);
        runUntilSettled();
        assertThat(db.rows("SELECT status,updated_ms FROM rank_mail_reward WHERE reward_id=702")).containsExactly("3," + (sealed + 2 * DAY + HOUR));
        verifyNoInteractions(mail);
    }

    @Test
    void 租约被别的副本接手之后_迟到的结果落不下() throws Exception {
        reward(701, GOOD, 0, sealed + 30 * DAY);
        var held = db.store.lease(RankH2.budget(), 701, sealed, 11);
        assertThat(db.store.lease(RankH2.budget(), 701, sealed + 9_999, 12)).as("租约没过期").isNull();
        assertThat(db.store.lease(RankH2.budget(), 701, sealed + 10_001, 12)).isNotNull();
        var delivered = new RankRewardPolicy.Step(RankStore.REWARD_DELIVERED, sealed);
        assertThatThrownBy(() -> db.store.settle(RankH2.budget(), held, delivered, 600, sealed, 1)).isInstanceOf(RankStore.Reject.class);
        assertThat(state(701)).isEqualTo("1,0,0");
    }

    @Test
    void 到期延迟只在扫描成功时更新() throws Exception {
        assertThat(dueDelay()).as("还没扫描成功过").isNaN();
        worker.tick();
        assertThat(dueDelay()).isZero();
        reward(701, GOOD, 0, sealed + 30 * DAY);
        mailAnswers(answer(0, 600));
        db.clock.addAndGet(5_000);
        worker.tick();
        assertThat(dueDelay()).isEqualTo(5);
        db.update("DROP TABLE rank_mail_reward");
        worker.tick();
        assertThat(dueDelay()).as("读失败保留上一次的值").isEqualTo(5);
        assertThat(meters.get("game.rank.reward.scan").tag("outcome", "error").counter().count()).isEqualTo(1);
        assertThat(meters.get("game.rank.reward.scan").tag("outcome", "ok").counter().count()).isEqualTo(2);
    }

    @Test
    void 一条落不下结果就结束本轮() throws Exception {
        var store = mock(RankStore.class);
        when(store.due(any(), anyLong())).thenReturn(List.of(new RankStore.Due(1, sealed), new RankStore.Due(2, sealed)));
        when(store.lease(any(), eq(1L), anyLong(), anyLong())).thenThrow(new SQLException("database is down"));
        var registry = new SimpleMeterRegistry();
        new RankRewardWorker(store, SECRET, registry, mail, db.clock::get).tick();
        verify(store, never()).lease(any(), eq(2L), anyLong(), anyLong());
        assertThat(registry.get("game.rank.reward.dispatch").tag("outcome", "error").counter().count()).isEqualTo(1);
    }
}
