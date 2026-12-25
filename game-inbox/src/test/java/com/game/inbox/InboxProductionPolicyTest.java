package com.game.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

/** 生产关不掉 TiDB 强读。原来看的是 Spring profile，部署只设运行模式、从不设它，等于没拦。 */
class InboxProductionPolicyTest {

    @ParameterizedTest
    @ValueSource(strings = {"prod", "production", "mistyped", ""})
    void 生产_写错的_没写的运行模式都不许关强读(String mode) {
        MockEnvironment environment = new MockEnvironment().withProperty("game.run-mode", mode);

        assertThatIllegalStateException().isThrownBy(() -> InboxConfiguration.inboxConnectionPolicy(environment, false))
                .withMessageContaining("game.inbox.require-tidb");
        assertThat(InboxConfiguration.inboxConnectionPolicy(environment, true)).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"dev", "test"})
    void 开发与测试可以关(String mode) {
        assertThat(InboxConfiguration.inboxConnectionPolicy(new MockEnvironment().withProperty("game.run-mode", mode), false)).isNotNull();
    }
}
