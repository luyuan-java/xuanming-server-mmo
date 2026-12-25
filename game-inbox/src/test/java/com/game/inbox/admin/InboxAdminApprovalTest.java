package com.game.inbox.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.game.inbox.InboxProperties;
import com.game.inbox.service.GmSanctions;
import com.game.inbox.store.InboxAdminStore;
import com.game.inbox.store.InboxGiftStore;
import com.game.proto.player_inbox.GmSanctionPlayerResponse;
import com.game.proto.player_inbox.RevokeCosmeticGiftsResponse;
import com.game.proto.player_inbox.VoidPlayerInboxItemResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** 三种运维写都要双人复核批准记录：缺了、自批、批准号对不上都是 403，且一次库都不碰。 */
class InboxAdminApprovalTest {

    private static final List<String> BAD_APPROVALS = List.of("{}",
            approval("900", "gm-a", "gm-a"),
            approval("901", "gm-a", "gm-b"),
            approval("900", "gm-c", "gm-b"));

    private final GmSanctions sanctions = mock(GmSanctions.class);
    private final InboxAdminStore admin = mock(InboxAdminStore.class);
    private final InboxGiftStore gifts = mock(InboxGiftStore.class);
    private final InboxAdminController controller = new InboxAdminController(sanctions, admin, gifts, new InboxProperties(List.of(), Duration.ofSeconds(3), 1, 1,
            Duration.ofSeconds(30), Duration.ofSeconds(60), Duration.ofDays(14), Duration.ofSeconds(30)));

    private static String approval(String id, String proposer, String approver) {
        return "{\"approval_id\":\"" + id + "\",\"proposer\":\"" + proposer + "\",\"approver\":\"" + approver + "\",\"approved_at_ms\":\"5\"}";
    }

    /** 以 gm-a 的身份过一遍鉴权过滤器再进控制器：控制器只认过滤器核过的操作人。 */
    private static int status(Function<HttpServletRequest, ResponseEntity<String>> call) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(InboxAdminAuthFilter.TOKEN_HEADER, "token");
        request.addHeader(InboxAdminAuthFilter.OPERATOR_HEADER, "gm-a");
        int[] status = new int[1];
        new InboxAdminAuthFilter("token").doFilter(request, new MockHttpServletResponse(),
                (http, response) -> status[0] = call.apply((HttpServletRequest) http).getStatusCode().value());
        return status[0];
    }

    @Test
    void 处置没有合格的批准就403_合格才入箱() throws Exception {
        String body = "{\"issued_at_ms\":\"1\",\"reason\":\"r\",\"block_gain\":{\"currency_type\":1},\"approval\":%s}";
        for (String bad : BAD_APPROVALS) {
            assertThat(status(http -> controller.sanction("7", "900", body.formatted(bad), http))).as(bad).isEqualTo(403);
        }
        verifyNoInteractions(sanctions);

        when(sanctions.sanction(any(), any(), any())).thenReturn(GmSanctionPlayerResponse.getDefaultInstance());
        assertThat(status(http -> controller.sanction("7", "900", body.formatted(approval("900", "gm-a", "gm-b")), http))).isEqualTo(200);
        verify(sanctions).sanction(any(), argThat(r -> r.getPlayerId() == 7 && r.getRequestId() == 900 && r.getOperator().equals("gm-a")
                && r.getApproval().getApprover().equals("gm-b")), any());
    }

    @Test
    void 赠礼撤回演练不要批准_发起必须有() throws Exception {
        when(gifts.revokeCosmeticGifts(any(), any(), any())).thenReturn(RevokeCosmeticGiftsResponse.getDefaultInstance());
        assertThat(status(http -> controller.revokeCosmeticGifts("7", null, "{\"dry_run\":true}", http))).isEqualTo(200);
        verify(gifts).revokeCosmeticGifts(any(), argThat(r -> r.getDryRun() && r.getSenderPlayerId() == 7 && r.getRequestId() == 0), any());

        String body = "{\"reason\":\"r\",\"expected_plan_digest\":\"d\",\"approval\":%s}";
        for (String bad : BAD_APPROVALS) {
            assertThat(status(http -> controller.revokeCosmeticGifts("7", "900", body.formatted(bad), http))).as(bad).isEqualTo(403);
        }
        assertThat(status(http -> controller.revokeCosmeticGifts("7", null, body.formatted("{}"), http))).as("发起要请求号").isEqualTo(400);
        verify(gifts).revokeCosmeticGifts(any(), any(), any());

        assertThat(status(http -> controller.revokeCosmeticGifts("7", "900", body.formatted(approval("900", "gm-a", "gm-b")), http))).isEqualTo(200);
        verify(gifts).revokeCosmeticGifts(any(), argThat(r -> !r.getDryRun() && r.getRequestId() == 900 && r.getOperator().equals("gm-a")), any());
    }

    @Test
    void 作废没有请求号_批准号只要合法_仍要两个人() throws Exception {
        String body = "{\"reason\":\"PLAYER_INBOX_VOID_CANCELLED\",\"approval\":%s}";
        for (String bad : List.of("{}", approval("900", "gm-a", "gm-a"), approval("x", "gm-a", "gm-b"), approval("900", "gm-c", "gm-b"))) {
            assertThat(status(http -> controller.voidItem("7", "1", "5", body.formatted(bad), http))).as(bad).isEqualTo(403);
        }
        verifyNoInteractions(admin);

        when(admin.voidItem(any(), any())).thenReturn(VoidPlayerInboxItemResponse.getDefaultInstance());
        assertThat(status(http -> controller.voidItem("7", "1", "5", body.formatted(approval("901", "gm-a", "gm-b")), http))).isEqualTo(200);
        verify(admin).voidItem(any(), argThat(p -> p.playerId() == 7 && p.seq() == 5 && p.operator().equals("gm-a")));
    }
}
