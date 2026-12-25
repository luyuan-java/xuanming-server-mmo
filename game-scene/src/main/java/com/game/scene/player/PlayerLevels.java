package com.game.scene.player;

/**
 * 角色等级的合法范围与生效口径（同 mmorpg {@code player_level_rules.h}）。上限是策划定的硬约束，存储等级与生效等级分开：
 * <ul>
 *   <li>存储等级（{@code ScenePlayer.level()}）加载时原样带着、存盘时原样写回，不按本版本的上限改写：
 *       调高上限后回滚时，压回的等级会随下一次存盘落库，升回去也恢复不了；</li>
 *   <li>玩法一律读 {@link #effective}；直读存储等级的只有存盘、经验升级判断（已到上限就不再升）与 GM 设等级。</li>
 * </ul>
 */
public final class PlayerLevels {

    /** 等级上限（基线 kMaxLevel；加点公式的满投点数也按它现算）。 */
    public static final int MAX_LEVEL = 85;

    private PlayerLevels() {
    }

    /** 可写入的等级：1..{@link #MAX_LEVEL}（0 不是合法等级）。协议里是 uint32，高位置位读成负数同样不合法。 */
    public static boolean isValid(int level) {
        return level >= 1 && level <= MAX_LEVEL;
    }

    /** 存储等级 → 玩法生效等级（基线 CappedLevel）：0 按 1，超过上限按上限（uint32 高位读成负数的同样是超大值）。 */
    public static int effective(int storedLevel) {
        if (storedLevel == 0) {
            return 1;
        }
        return isValid(storedLevel) ? storedLevel : MAX_LEVEL;
    }
}
