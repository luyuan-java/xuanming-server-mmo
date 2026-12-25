package com.game.scene.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.token.GmRequestAuth;
import com.game.common.token.GmShutdownHandler;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

/** GM 查实体的 HTTP 适配：与停机同一道鉴权但方法名不同，签名覆盖要查的人；拒绝时不碰场景。 */
class GmDescribeEntityControllerTest {

    private static final byte[] SECRET = "gm-secret".getBytes(StandardCharsets.UTF_8);
    private static final long NOW = 1_800_000_000L;

    private final AtomicInteger nonces = new AtomicInteger();
    private final List<String> asked = new ArrayList<>();
    private final GmDescribeEntityController controller = controller(SECRET, (playerId, values) -> {
        asked.add(Long.toUnsignedString(playerId) + (values ? "+values" : ""));
        return playerId == 1001 ? "player=1001" : null;
    });

    private static GmDescribeEntityController controller(byte[] secret, GmDescribeEntityController.EntityDescriber describer) {
        return new GmDescribeEntityController(new GmShutdownHandler(GmShutdownController.METHOD,
                new GmRequestAuth(secret, 300, () -> NOW), () -> new GmShutdownHandler.Identity(1, 7, "scene-a"), () -> 5, false),
                describer);
    }

    private MockHttpServletRequest signed(String method, String signedReason, String sentReason) {
        String ts = Long.toString(NOW);
        String nonce = "n" + nonces.incrementAndGet();
        MockHttpServletRequest request = new MockHttpServletRequest("POST", GmDescribeEntityController.PATH);
        request.setRemoteAddr("127.0.0.1");
        request.addHeader(GmShutdownHandler.OPERATOR_HEADER, "ops");
        request.addHeader(GmShutdownHandler.TIMESTAMP_HEADER, ts);
        request.addHeader(GmShutdownHandler.NONCE_HEADER, nonce);
        request.addHeader(GmShutdownHandler.SIGNATURE_HEADER,
                GmRequestAuth.sign(SECRET, GmRequestAuth.canonical(method, "1:7:scene-a", "ops", ts, nonce, signedReason)));
        request.addHeader(GmShutdownHandler.REASON_HEADER, sentReason);
        return request;
    }

    private static int status(ResponseEntity<Map<String, Object>> response) {
        return response.getStatusCode().value();
    }

    @Test
    void 签过名才查_缺省不带值_人不在本节点也写明() {
        ResponseEntity<Map<String, Object>> here = controller.describe(signed(GmDescribeEntityController.METHOD, "1001", "1001"));
        assertThat(status(here)).isEqualTo(200);
        assertThat(here.getBody()).containsEntry("description", "player=1001");

        MockHttpServletRequest withValues = signed(GmDescribeEntityController.METHOD, "1002", "1002");
        withValues.setParameter("include_values", "true");
        ResponseEntity<Map<String, Object>> elsewhere = controller.describe(withValues);
        assertThat(status(elsewhere)).isEqualTo(200);
        assertThat(elsewhere.getBody()).containsEntry("description", GmDescribeEntityController.NOT_HERE);
        assertThat(asked).containsExactly("1001", "1002+values");
    }

    @Test
    void 停机的签名_换过查询对象_原因不是玩家号_没配密钥_都拒且不碰场景() {
        assertThat(status(controller.describe(signed(GmShutdownController.METHOD, "1001", "1001")))).as("停机的签名").isEqualTo(403);
        assertThat(status(controller.describe(signed(GmDescribeEntityController.METHOD, "1001", "1002")))).as("签的是别人")
                .isEqualTo(403);
        assertThat(status(controller.describe(signed(GmDescribeEntityController.METHOD, "maintenance", "maintenance"))))
                .as("签名对但不是玩家号").isEqualTo(403);
        assertThat(status(controller(null, (playerId, values) -> {
            throw new AssertionError("must not be reached");
        }).describe(signed(GmDescribeEntityController.METHOD, "1001", "1001")))).as("没配密钥").isEqualTo(403);
        assertThat(asked).isEmpty();
    }

    @Test
    void 场景没应答回503() {
        GmDescribeEntityController down = controller(SECRET, (playerId, values) -> {
            throw new IllegalStateException("scene node is not running");
        });
        assertThat(status(down.describe(signed(GmDescribeEntityController.METHOD, "1001", "1001")))).isEqualTo(503);
    }
}
