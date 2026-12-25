package com.game.scene.admin;

import com.game.common.token.GmShutdownHandler;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * GM 查实体（同主仓 {@code Scene.GmDescribeEntity}）：看一名在本节点上的玩家此刻内存里有哪些状态，排障用，只读。只在管理端口上，
 * 鉴权与签名停机同一道（{@link GmShutdownHandler#refusal}：只收本机来的请求，{@code GAME_GM_ADMIN_SECRET} 没配一律拒），方法名不同，
 * 停机的签名拿来不通过。
 *
 * <p>{@code POST /gm/describe-entity[?include_values=true]}：查谁由签过名的原因头给（player_id 十进制），换个人就得重签。
 * 回 {@code {"description": "..."}}；人不在本节点也是 200，描述里写明。值只出现在这次应答里，日志只记谁查了谁。
 */
@RestController
public class GmDescribeEntityController {

    public static final String PATH = "/gm/describe-entity";
    public static final String METHOD = "Scene.GmDescribeEntity";
    static final String NOT_HERE = "player not on this node";

    private static final Logger log = LoggerFactory.getLogger(GmDescribeEntityController.class);

    /** 描述一名玩家；不在本节点为 null，场景没在运行或没及时应答抛异常。 */
    @FunctionalInterface
    public interface EntityDescriber {
        String describe(long playerId, boolean includeValues) throws Exception;
    }

    private final GmShutdownHandler auth;
    private final EntityDescriber describer;

    public GmDescribeEntityController(GmShutdownHandler gmShutdownHandler, EntityDescriber describer) {
        this.auth = gmShutdownHandler;
        this.describer = describer;
    }

    @PostMapping(PATH)
    public ResponseEntity<Map<String, Object>> describe(HttpServletRequest request) {
        GmShutdownHandler.Request signed = GmShutdownController.signed(request);
        GmShutdownHandler.Reply refused = auth.refusal(METHOD, signed);
        if (refused != null) {
            return ResponseEntity.status(refused.status()).body(refused.body());
        }
        long playerId;
        try {
            playerId = Long.parseUnsignedLong(GmShutdownHandler.decode(signed.encodedReason()));
        } catch (NumberFormatException e) {
            log.error("GM describe entity rejected, the signed reason is not a player id operator={}", signed.operator());
            return ResponseEntity.status(403).body(Map.of("error", "forbidden"));
        }
        boolean includeValues = "true".equals(request.getParameter("include_values"));
        String description;
        try {
            description = describer.describe(playerId, includeValues);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("GM describe entity failed operator={} player={}", signed.operator(), Long.toUnsignedString(playerId), e);
            return ResponseEntity.status(503).body(Map.of("error", "not_running"));
        }
        log.info("GM describe entity operator={} player={} found={} values={}", signed.operator(),
                Long.toUnsignedString(playerId), description != null, includeValues);
        return ResponseEntity.ok(Map.of("description", description == null ? NOT_HERE : description));
    }
}
