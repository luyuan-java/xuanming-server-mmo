package com.game.gm;

import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 独立 Web GM 管理后台配置（{@code game.gm.*}）。密钥统一经环境变量读取，不落配置文件明文。 */
@ConfigurationProperties("game.gm")
public record GmAdminProperties(
        String gatewayUrl,
        String gatewayAdminKey,
        Boolean mailEnabled,
        Boolean matchOpsEnabled,
        Boolean playerCommandsEnabled,
        Long callBudgetMs,
        Map<String, OperatorEntry> operators,
        Boolean allowInsecureInternalGateway,
        Ops ops,
        Oidc oidc) {

    public record OperatorEntry(String username, List<String> permissions) {
    }

    /**
     * 运维命令里走 HTTP 管理口的下游地址；留空就是那条通道关着。
     *
     * @param mallSubject 商城管理口认的主体名，两边必须一致
     */
    public record Ops(String mallUrl, String mallSubject, String inboxUrl, String tradeUrl) {
        public Ops {
            mallUrl = text(mallUrl);
            mallSubject = text(mallSubject).isEmpty() ? "mall-admin" : text(mallSubject);
            inboxUrl = text(inboxUrl);
            tradeUrl = text(tradeUrl);
        }
    }

    /**
     * 管理员身份提供方；{@code issuer} 留空就是没有接。
     *
     * @param roleMapping 分组到标准角色的映射，JSON 对象，例如 {@code {"ops-team":"gm_operator"}}
     */
    public record Oidc(String issuer, String audience, String jwksUrl, String roleMapping) {
        public Oidc {
            issuer = text(issuer);
            audience = text(audience);
            jwksUrl = text(jwksUrl);
            roleMapping = text(roleMapping);
        }
    }

    private static String text(String value) {
        return value == null ? "" : value.strip();
    }

    public GmAdminProperties {
        gatewayUrl = (gatewayUrl == null || gatewayUrl.isBlank()) ? "http://127.0.0.1:18106" : gatewayUrl.strip();
        gatewayAdminKey = gatewayAdminKey == null ? "" : gatewayAdminKey.strip();
        mailEnabled = mailEnabled != null && mailEnabled;
        matchOpsEnabled = matchOpsEnabled != null && matchOpsEnabled;
        playerCommandsEnabled = playerCommandsEnabled != null && playerCommandsEnabled;
        callBudgetMs = callBudgetMs == null ? 5000L : callBudgetMs;
        if (callBudgetMs <= 0 || callBudgetMs > 10_000L) {
            throw new IllegalArgumentException("game.gm.call-budget-ms 必须在 [1, 10000] ms 内: " + callBudgetMs);
        }
        operators = operators == null ? Map.of() : Map.copyOf(operators);
        allowInsecureInternalGateway = allowInsecureInternalGateway != null && allowInsecureInternalGateway;
        ops = ops == null ? new Ops("", "", "", "") : ops;
        oidc = oidc == null ? new Oidc("", "", "", "") : oidc;
    }
}
