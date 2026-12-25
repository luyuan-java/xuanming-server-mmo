package com.game.gm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

/** 验签公钥的取用规则：什么时候重取、取不到时还能用多久、从没取到过就不放行。 */
class OidcKeySourceTest {

    private final ObjectMapper json = new ObjectMapper();
    private long nowNanos = 1;
    private int fetches;
    private String jwks;
    private OidcKeySource keys;

    @BeforeEach
    void setUp() {
        keys = new OidcKeySource(json, () -> {
            fetches++;
            if (jwks == null) {
                throw new IOException("identity provider is down");
            }
            return jwks.getBytes(StandardCharsets.UTF_8);
        }, () -> nowNanos);
    }

    private void pass(Duration time) {
        nowNanos += time.toNanos();
    }

    private String jwks(String... kids) throws Exception {
        return json.writeValueAsString(Map.of("keys", Arrays.stream(kids).map(OidcKeySourceTest::ed25519).toList()));
    }

    private static Map<String, String> ed25519(String kid) {
        try {
            byte[] encoded = KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic().getEncoded();
            byte[] raw = Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length);
            return Map.of("kid", kid, "kty", "OKP", "crv", "Ed25519", "x", Base64.getUrlEncoder().withoutPadding().encodeToString(raw));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void 一小时内复用_过期重取_不认识的kid一分钟最多取一次() throws Exception {
        jwks = jwks("k1");
        assertThat(keys.find("k1")).isNotNull();
        pass(Duration.ofMinutes(59));
        assertThat(keys.find("k1")).isNotNull();
        assertThat(fetches).isEqualTo(1);

        // 身份提供方换了钥匙：不认识的 kid 立刻重取
        jwks = jwks("k2");
        assertThat(keys.find("k2")).isNotNull();
        assertThat(fetches).isEqualTo(2);
        // 拿着乱写的 kid 反复来问，不会把身份提供方打爆
        assertThat(keys.find("nobody")).isNull();
        assertThat(keys.find("nobody")).isNull();
        assertThat(fetches).isEqualTo(2);
        pass(Duration.ofMinutes(1));
        assertThat(keys.find("nobody")).isNull();
        assertThat(fetches).isEqualTo(3);

        pass(Duration.ofHours(1));
        assertThat(keys.find("k2")).isNotNull();
        assertThat(fetches).isEqualTo(4);
    }

    @Test
    void 取不到时接着用手上这份至多一天_从没取到过就回503() throws Exception {
        assertUnavailable("k1");
        jwks = jwks("k1");
        // 一分钟内不重取：第一次失败之后马上再来还是 503
        assertUnavailable("k1");
        pass(Duration.ofMinutes(1));
        assertThat(keys.find("k1")).isNotNull();

        jwks = null;
        pass(Duration.ofHours(23));
        assertThat(keys.find("k1")).isNotNull();
        pass(Duration.ofHours(1));
        assertUnavailable("k1");
    }

    private void assertUnavailable(String kid) {
        assertThatThrownBy(() -> keys.find(kid)).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode().value()).isEqualTo(503));
    }

    @Test
    void 令牌没写kid时_只有一把公钥才认() throws Exception {
        jwks = jwks("k1");
        assertThat(keys.find("")).isNotNull();
        jwks = jwks("k1", "k2");
        pass(Duration.ofHours(1));
        assertThat(keys.find("")).isNull();
    }

    @Test
    void 公钥集里夹着用不上的公钥_其余照用_一把可用的都没有才算错() throws Exception {
        String mixed = json.writeValueAsString(Map.of("keys", List.of(
                Map.of("kid", "p384", "kty", "EC", "crv", "P-384", "x", "AA", "y", "AA"),
                Map.of("kid", "x25519", "kty", "OKP", "crv", "X25519", "x", "AA"),
                Map.of("kid", "enc", "kty", "RSA", "use", "enc", "n", "AQ", "e", "AQAB"),
                Map.of("kid", "hs", "kty", "oct", "k", "AA"),
                ed25519("ok"))));
        assertThat(OidcJwtVerifier.parseJwks(json, mixed)).containsOnlyKeys("ok");
        assertThatThrownBy(() -> OidcJwtVerifier.parseJwks(json, "{\"keys\":[{\"kid\":\"hs\",\"kty\":\"oct\",\"k\":\"AA\"}]}"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
