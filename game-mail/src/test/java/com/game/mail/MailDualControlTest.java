package com.game.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.game.api.MailAdminService;
import com.game.discovery.serviceauth.AdminApprovals;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.proto.common.base.AdminApproval;
import com.game.proto.mail.SendMailRequest;
import com.game.proto.mail.SendMailResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 后台发信（caller=admin）强验双人复核记录（approval_id == request_id）；系统生产方不用带，带了就得合格，落库的留痕才可信。 */
class MailDualControlTest {

    private static final String ADMIN_SECRET = "0123456789abcdef0123456789abcdef";
    private static final String RANK_SECRET = "fedcba9876543210fedcba9876543210";

    @Test
    void 管理员发信无批准或请求号不符被拒_双人批准放行_系统生产方rank不受双人复核限制() throws Exception {
        MailStore store = mock(MailStore.class);
        when(store.send(anyString(), anyInt(), any(), any()))
                .thenReturn(SendMailResponse.newBuilder().setMailId(101L).build());
        MailNotifications notifications = mock(MailNotifications.class);
        long now = 1_700_000_000_000L;
        ServiceCallSignatures sigs = new ServiceCallSignatures(
                Map.of("admin", ADMIN_SECRET, "rank", RANK_SECRET), () -> now);

        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        try (MailProvider provider = new MailProvider(store, sigs, notifications, meters, false, "prod")) {
            // 1. admin 不带 AdminApproval -> 拒收，不碰 store
            SendMailRequest unapproved = ServiceCallSignatures.sign(
                    MailAdminService.PERSONAL_METHOD,
                    SendMailRequest.newBuilder().setRequestId(10001L).setRecipientPlayerId(42L).build(),
                    "admin", ADMIN_SECRET, now);
            SendMailResponse r1 = provider.sendPersonalMail(unapproved).join();
            assertThat(r1.getErrorMessage().getId()).isNotZero();
            verify(store, never()).send(anyString(), anyInt(), any(), any());

            // 2. admin 带合法双人批准且 approval_id == request_id -> 放行
            SendMailRequest approved = ServiceCallSignatures.sign(
                    MailAdminService.PERSONAL_METHOD,
                    SendMailRequest.newBuilder().setRequestId(10002L).setRecipientPlayerId(42L)
                            .setApproval(AdminApproval.newBuilder()
                                    .setApprovalId("10002").setProposer("alice").setApprover("bob").setApprovedAtMs(now))
                            .build(),
                    "admin", ADMIN_SECRET, now);
            SendMailResponse r2 = provider.sendPersonalMail(approved).join();
            assertThat(r2.getErrorMessage().getId()).isZero();
            assertThat(r2.getMailId()).isEqualTo(101L);

            // 3. 系统生产方 rank 不带 AdminApproval 照常放行
            SendMailRequest fromRank = ServiceCallSignatures.sign(
                    MailAdminService.PERSONAL_METHOD,
                    SendMailRequest.newBuilder().setRequestId(90001L).setRecipientPlayerId(42L).build(),
                    "rank", RANK_SECRET, now);
            SendMailResponse r3 = provider.sendPersonalMail(fromRank).join();
            assertThat(r3.getErrorMessage().getId()).isZero();

            // 4. 系统生产方带了自批的假记录 -> 拒收，不落库
            SendMailRequest forged = ServiceCallSignatures.sign(
                    MailAdminService.PERSONAL_METHOD,
                    SendMailRequest.newBuilder().setRequestId(90002L).setRecipientPlayerId(42L)
                            .setApproval(AdminApproval.newBuilder()
                                    .setApprovalId("90002").setProposer("alice").setApprover("alice").setApprovedAtMs(now))
                            .build(),
                    "rank", RANK_SECRET, now);
            assertThat(provider.sendPersonalMail(forged).join().getErrorMessage().getId()).isNotZero();
            verify(store, times(2)).send(anyString(), anyInt(), any(), any());
        }
    }

    @Test
    void 应急开关只在非生产可用且每次放行计数_生产打开即拒启() throws Exception {
        MailStore store = mock(MailStore.class);
        when(store.send(anyString(), anyInt(), any(), any()))
                .thenReturn(SendMailResponse.newBuilder().setMailId(101L).build());
        MailNotifications notifications = mock(MailNotifications.class);
        long now = 1_700_000_000_000L;
        ServiceCallSignatures sigs = new ServiceCallSignatures(Map.of("admin", ADMIN_SECRET), () -> now);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        try (MailProvider provider = new MailProvider(store, sigs, notifications, meters, true, "dev")) {
            SendMailRequest unapproved = ServiceCallSignatures.sign(
                    MailAdminService.PERSONAL_METHOD,
                    SendMailRequest.newBuilder().setRequestId(10001L).setRecipientPlayerId(42L).build(),
                    "admin", ADMIN_SECRET, now);
            assertThat(provider.sendPersonalMail(unapproved).join().getErrorMessage().getId()).isZero();
        }
        assertThat(meters.get(AdminApprovals.UNAPPROVED_METRIC).tags("service", "mail", "action", "send_mail").counter().count())
                .isEqualTo(1);
        assertThatThrownBy(() -> new MailProvider(store, sigs, notifications, meters, true, "prod"))
                .isInstanceOf(IllegalStateException.class);
    }
}
