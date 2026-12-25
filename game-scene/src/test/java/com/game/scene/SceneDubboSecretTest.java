package com.game.scene;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.RunMode;
import com.game.common.token.DubboCallAuth;
import com.game.scene.battle.PlayerBattleService.BattleTerminalReviewer;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * scene 装配阶段的拒绝启动。跑资产通道的 Dubbo 提供方之后，{@code GAME_DUBBO_SECRET} 变成必填：缺失在单例创建阶段就拒绝启动
 * （guild-economy-spec §7.6）。
 */
class SceneDubboSecretTest {

    @Test
    void 缺GAME_DUBBO_SECRET拒绝启动_配了就放行() {
        SceneNodeConfiguration configuration = new SceneNodeConfiguration();
        assertThatThrownBy(() -> configuration.sceneDubboCallAuth(new MockEnvironment()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(DubboCallAuth.SECRET_ENV);
        assertThatThrownBy(() -> configuration.sceneDubboCallAuth(
                new MockEnvironment().withProperty(DubboCallAuth.SECRET_ENV, "   ")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(configuration.sceneDubboCallAuth(
                new MockEnvironment().withProperty(DubboCallAuth.SECRET_ENV, "scene-test-secret"))).isNotNull();
    }

    /** 没有 match 终局可查的场景会在结算还可能到达时放人、放掉道具预留，生产不许这样跑。 */
    @Test
    void 生产没接对局终局查询拒绝启动_开发放行() {
        assertThatThrownBy(() -> SceneNodeConfiguration.requireTerminalReviewer(null, RunMode.PROD))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("GLOBAL_MATCH_ENABLED");
        assertThat(SceneNodeConfiguration.requireTerminalReviewer(null, RunMode.DEV)).isNull();
        BattleTerminalReviewer reviewer = battleId -> new CompletableFuture<>();
        assertThat(SceneNodeConfiguration.requireTerminalReviewer(reviewer, RunMode.PROD)).isSameAs(reviewer);
    }
}
