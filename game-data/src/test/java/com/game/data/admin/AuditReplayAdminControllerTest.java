package com.game.data.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.data.metrics.DataMetrics;
import com.game.data.testing.DataSqlFixture;
import com.game.data.tools.FallbackReplayer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.server.ResponseStatusException;

class AuditReplayAdminControllerTest {

    private static final String LOG = "2026-12-25 WARN game.audit.fallback : transaction result=no_id tx_id=0 time_ms=200 reason=9 kind=1 from=0"
            + " to=1001 currency_type=0 delta=6 before=0 after=6 item_uuid=0 item_config_id=0 item_quantity=0 correlation_id=0 zone=1 extra=回灌\n"
            + "2026-12-25 INFO something else\n";

    private static MockHttpServletRequest request(byte[] body) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", AuditReplayAdminController.PATH);
        request.setServletPath(AuditReplayAdminController.PATH);
        request.setContentType("text/plain; charset=utf-8");
        request.setContent(body);
        request.addHeader(AdminAuthFilter.TOKEN_HEADER, "secret");
        request.addHeader(AdminAuthFilter.OPERATOR_HEADER, "ops");
        return request;
    }

    /** 经过鉴权过滤器再进处理方法，与容器里同一条路。 */
    private static FallbackReplayer.Stats replay(AuditReplayAdminController controller, boolean dryRun, byte[] body) throws Exception {
        AtomicReference<FallbackReplayer.Stats> stats = new AtomicReference<>();
        AtomicReference<Exception> failure = new AtomicReference<>();
        new AdminAuthFilter("secret", new DataMetrics(new SimpleMeterRegistry())).doFilter(request(body), new MockHttpServletResponse(), (req, res) -> {
            try {
                stats.set(controller.replay(dryRun, (HttpServletRequest) req));
            } catch (Exception e) {
                failure.set(e);
            }
        });
        if (failure.get() != null) {
            throw failure.get();
        }
        return stats.get();
    }

    @Test
    void 回灌进流水表_同样的内容再提交一次不重复() throws Exception {
        try (DataSqlFixture db = DataSqlFixture.create()) {
            var controller = new AuditReplayAdminController(db.dataSource, db.ops, () -> OptionalLong.of(5_001));
            byte[] log = LOG.getBytes(StandardCharsets.UTF_8);

            assertThat(replay(controller, true, log).transactions()).isEqualTo(1);
            assertThat(db.count("audit_replay_line")).as("只解析时什么也不写").isZero();
            assertThat(new ObjectMapper().writeValueAsString(replay(controller, false, log)))
                    .contains("\"lines\":2", "\"inserted\":1", "\"new_ids\":1", "\"already_replayed\":0", "\"aborted\":false");
            assertThat(replay(controller, false, log).alreadyReplayed()).isEqualTo(1);
            assertThat(db.count("transaction_log")).isEqualTo(1);
        }
    }

    @Test
    void 没过鉴权的直接调用与太大的请求体_都不碰库() {
        DataSource dataSource = mock(DataSource.class);
        var controller = new AuditReplayAdminController(dataSource, null, OptionalLong::empty);

        assertThatThrownBy(() -> controller.replay(false, request(LOG.getBytes(StandardCharsets.UTF_8))))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED));
        assertThatThrownBy(() -> replay(controller, false, new byte[AuditReplayAdminController.MAX_BYTES + 1]))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE));
        verifyNoInteractions(dataSource);
    }
}
