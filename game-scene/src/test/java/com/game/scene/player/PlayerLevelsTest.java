package com.game.scene.player;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.combat.CombatDamageRules;
import org.junit.jupiter.api.Test;

/** 对照 mmorpg {@code PlayerLevelRulesTest}。 */
class PlayerLevelsTest {

    @Test
    void 伤害公式的等级系数封顶与玩家等级上限一致() {
        // 基线 combat_damage_rules_test LevelFactorCapMatchesPlayerLevelCap
        assertThat(CombatDamageRules.LEVEL_FACTOR_MAX_LEVEL).isEqualTo(PlayerLevels.MAX_LEVEL);
    }

    @Test
    void GM设等级只接受1到85() {
        assertThat(PlayerLevels.isValid(0)).isFalse();
        assertThat(PlayerLevels.isValid(1)).isTrue();
        assertThat(PlayerLevels.isValid(PlayerLevels.MAX_LEVEL)).isTrue();
        assertThat(PlayerLevels.isValid(PlayerLevels.MAX_LEVEL + 1)).isFalse();
        assertThat(PlayerLevels.isValid(200)).isFalse();
        assertThat(PlayerLevels.isValid(-1)).as("uint32 0xFFFFFFFF").isFalse();
    }

    @Test
    void 生效等级_0按1_超限按上限_合法等级原样() {
        assertThat(PlayerLevels.effective(0)).isEqualTo(1);
        assertThat(PlayerLevels.effective(30)).isEqualTo(30);
        assertThat(PlayerLevels.effective(85)).isEqualTo(85);
        assertThat(PlayerLevels.effective(86)).isEqualTo(85);
        assertThat(PlayerLevels.effective(Integer.MAX_VALUE)).as("存储层把超出 int 的无符号值饱和到这里").isEqualTo(85);
        assertThat(PlayerLevels.effective(-1)).as("uint32 高位读成负数，同样是超大值").isEqualTo(85);
    }
}
