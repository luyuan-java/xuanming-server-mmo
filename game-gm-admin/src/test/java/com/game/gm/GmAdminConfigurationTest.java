package com.game.gm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

/** 登录方式的装配：生产必须接身份提供方，本地口令只在开发与测试环境认；分组映射写错就拒启。 */
class GmAdminConfigurationTest {

    private static final String URL = "http://127.0.0.1:1";

    private final ObjectMapper json = new ObjectMapper();
    private final GmAdminConfiguration configuration = new GmAdminConfiguration();

    private GmAdminAuth auth(GmAdminProperties.Oidc oidc, String runMode) {
        GmAdminProperties properties = new GmAdminProperties(URL, null, null, null, null, null,
                Map.of("local-token", new GmAdminProperties.OperatorEntry("local", List.of("*"))), null, null, oidc);
        try (GmHttp http = new GmHttp(properties)) {
            return configuration.gmAdminAuth(properties, json, http, runMode);
        }
    }

    private static MockHttpServletRequest localToken() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Gm-Token", "local-token");
        return request;
    }

    @Test
    void 生产没接身份提供方就拒启_接了也不认本地口令() {
        // 没写运行模式按生产算
        for (String runMode : new String[] {"prod", "", "oops"}) {
            assertThatThrownBy(() -> auth(null, runMode)).isInstanceOf(IllegalStateException.class).hasMessageContaining("game.gm.oidc");
        }
        GmAdminAuth production = auth(new GmAdminProperties.Oidc("https://idp.example", "gm", URL + "/jwks", "{\"ops\":\"gm_operator\"}"), "prod");
        assertThatThrownBy(() -> production.authenticate(localToken())).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode().value()).isEqualTo(401));
        assertThat(auth(null, "dev").authenticate(localToken()).username()).isEqualTo("local");
    }

    @Test
    void 验签公钥不收内网明文地址() {
        assertThatThrownBy(() -> auth(new GmAdminProperties.Oidc("https://idp.example", "gm", "http://idp.internal/jwks",
                "{\"ops\":\"gm_operator\"}"), "prod")).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("oidc.jwks-url");
    }

    @Test
    void 分组映射到三个标准角色_写错角色或没有映射都拒启() {
        assertThat(GmAdminConfiguration.groupPermissions(json, "{\"ops\":\"gm_operator\",\"leads\":\"gm_approver\"}"))
                .containsOnlyKeys("ops", "leads").containsEntry("leads", GmAdminAuth.ROLES.get("gm_approver"));
        for (String mapping : new String[] {"", "{}", "[]", "not json", "{\"ops\":\"gm_root\"}"}) {
            assertThatThrownBy(() -> GmAdminConfiguration.groupPermissions(json, mapping)).as(mapping)
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("role-mapping");
        }
    }

    @Test
    void 操作员只能起草_复核员只能批准_审计员只读() {
        for (String target : GmOpsCatalog.TARGETS) {
            String prepare = GmOpsCatalog.permission(target, "prepare");
            String approve = GmOpsCatalog.permission(target, "approve");
            assertThat(GmAdminAuth.ROLES.get("gm_operator")).contains(prepare).doesNotContain(approve);
            assertThat(GmAdminAuth.ROLES.get("gm_approver")).contains(approve).doesNotContain(prepare);
            assertThat(GmAdminAuth.ROLES.get("gm_auditor")).contains(GmOpsCatalog.permission(target, "read")).doesNotContain(prepare, approve);
        }
    }
}
