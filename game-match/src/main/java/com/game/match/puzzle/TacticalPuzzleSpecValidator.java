package com.game.match.puzzle;

import com.game.match.ranked.RankedTables;
import com.game.proto.TacticalPuzzleEnemySpec;
import com.game.proto.TacticalPuzzleSpec;

/**
 * 万象残局坊 V1（UGC 回合解谜工坊）输入、盘面白名单与确定性种子校验器（对齐 Go {@code go/match/internal/puzzle/spec.go}）。
 */
public final class TacticalPuzzleSpecValidator {

    public static final int WORKSHOP_DUNGEON_ID = 314;

    public static final int MIN_ROUND_LIMIT = 1;
    public static final int MAX_ROUND_LIMIT = 6;
    public static final int MIN_CHAR_PRESET_ID = 101;
    public static final int MAX_CHAR_PRESET_ID = 103;
    public static final int MIN_PET_PRESET_ID = 201;
    public static final int MAX_PET_PRESET_ID = 203;
    public static final int MAX_FORMATION_ID = 5;
    public static final int MIN_MONSTER_ID = 311;
    public static final int MAX_MONSTER_ID = 316;
    public static final int MIN_ENEMIES = 1;
    public static final int MAX_ENEMIES = 3;
    public static final int PLAYER_MIN_HP_PCT = 15;
    public static final int PLAYER_MAX_HP_PCT = 100;
    public static final int PLAYER_MIN_MP_PCT = 20;
    public static final int PLAYER_MAX_MP_PCT = 100;
    public static final int PLAYER_MAX_SHIELD_PCT = 50;
    public static final int MAX_PLAYER_DEBUFF_KIND = 3;
    public static final int ENEMY_MIN_HP_PCT = 10;
    public static final int ENEMY_MAX_HP_PCT = 150;
    public static final int ENEMY_MAX_SHIELD_PCT = 60;
    public static final int MIN_SPEED_DELTA_PCT = -30;
    public static final int MAX_SPEED_DELTA_PCT = 30;
    public static final int MAX_ENEMY_BUFF_KIND = 4;
    public static final int MAX_LEYLINE_ELEMENT = 5;

    public static final int MAX_PUZZLES_PER_PLAYER = 10;
    public static final int DEFAULT_LIST_LIMIT = 20;
    public static final int MAX_LIST_LIMIT = 30;

    public static final int MIN_TITLE_CODE_POINTS = 4;
    public static final int MAX_TITLE_CODE_POINTS = 20;
    public static final int MAX_HINT_CODE_POINTS = 40;

    public static final int MAX_TAG_MASK = (1 << 6) - 1;
    public static final int MAX_TAGS_PER_ITEM = 2;

    public static final int STATE_DRAFT = 1;
    public static final int STATE_PUBLISHED = 2;

    public record NormalizedText(String title, String hint) {
    }

    private TacticalPuzzleSpecValidator() {
    }

    /** 题面的全部白名单。禁招（0 = 不禁）只能选所选人宠预设带着的技能，按论剑预设表查，不另抄名单。 */
    public static boolean isValidSpec(TacticalPuzzleSpec spec, RankedTables presets) {
        if (spec == null) {
            return false;
        }
        int roundLimit = spec.getRoundLimit();
        if (roundLimit < MIN_ROUND_LIMIT || roundLimit > MAX_ROUND_LIMIT) {
            return false;
        }
        int charPreset = spec.getCharacterPresetId();
        if (charPreset < MIN_CHAR_PRESET_ID || charPreset > MAX_CHAR_PRESET_ID) {
            return false;
        }
        int petPreset = spec.getPetPresetId();
        if (petPreset != 0 && (petPreset < MIN_PET_PRESET_ID || petPreset > MAX_PET_PRESET_ID)) {
            return false;
        }
        int formationId = spec.getFormationId();
        if (formationId < 0 || formationId > MAX_FORMATION_ID) {
            return false;
        }
        int playerHp = spec.getPlayerInitialHpPct();
        if (playerHp < PLAYER_MIN_HP_PCT || playerHp > PLAYER_MAX_HP_PCT) {
            return false;
        }
        int playerMp = spec.getPlayerInitialMpPct();
        if (playerMp < PLAYER_MIN_MP_PCT || playerMp > PLAYER_MAX_MP_PCT) {
            return false;
        }
        int playerShield = spec.getPlayerInitialShieldPct();
        if (playerShield < 0 || playerShield > PLAYER_MAX_SHIELD_PCT) {
            return false;
        }
        int playerDebuff = spec.getPlayerInitialDebuffKind();
        if (playerDebuff < 0 || playerDebuff > MAX_PLAYER_DEBUFF_KIND) {
            return false;
        }
        int leylineVal = spec.getLeylineElementValue();
        if (leylineVal < 0 || leylineVal > MAX_LEYLINE_ELEMENT) {
            return false;
        }
        int banned = spec.getBannedSkillId();
        if (banned != 0 && !presets.presetCarriesSkill(charPreset, banned) && !presets.presetCarriesSkill(petPreset, banned)) {
            return false;
        }
        int enemyCount = spec.getEnemiesCount();
        if (enemyCount < MIN_ENEMIES || enemyCount > MAX_ENEMIES) {
            return false;
        }
        for (TacticalPuzzleEnemySpec enemy : spec.getEnemiesList()) {
            int monId = enemy.getMonsterTableId();
            if (monId < MIN_MONSTER_ID || monId > MAX_MONSTER_ID) {
                return false;
            }
            int hpPct = enemy.getInitialHpPct();
            if (hpPct < ENEMY_MIN_HP_PCT || hpPct > ENEMY_MAX_HP_PCT) {
                return false;
            }
            int shieldPct = enemy.getInitialShieldPct();
            if (shieldPct < 0 || shieldPct > ENEMY_MAX_SHIELD_PCT) {
                return false;
            }
            int speedDelta = enemy.getSpeedDeltaPct();
            if (speedDelta < MIN_SPEED_DELTA_PCT || speedDelta > MAX_SPEED_DELTA_PCT) {
                return false;
            }
            int buffKind = enemy.getInitialBuffKind();
            if (buffKind < 0 || buffKind > MAX_ENEMY_BUFF_KIND) {
                return false;
            }
        }
        return true;
    }

    /** 按 (puzzleId, specRevision) 确定性派生非零战斗 RNG 种子（与 Go puzzle.DeterministicSeed 逐位同源）。 */
    public static long deterministicSeed(long puzzleId, int specRevision) {
        long x = puzzleId ^ (Integer.toUnsignedLong(specRevision) * 0x9E3779B97F4A7C15L) ^ 0xA0761D6478BD642FL;
        x += 0x9E3779B97F4A7C15L;
        x = (x ^ (x >>> 30)) * 0xBF58476D1CE4E5B9L;
        x = (x ^ (x >>> 27)) * 0x94D049BB133111EBL;
        x = x ^ (x >>> 31);
        return x == 0L ? 1L : x;
    }

    public static boolean isValidTagMask(int mask) {
        if ((mask & ~MAX_TAG_MASK) != 0) {
            return false;
        }
        return Integer.bitCount(mask) <= MAX_TAGS_PER_ITEM;
    }

    public static NormalizedText normalizeAndValidateText(String rawTitle, String rawHint) {
        String title = rawTitle == null ? "" : rawTitle.trim();
        String hint = rawHint == null ? "" : rawHint.trim();
        if (hasControlCodePoint(title) || hasControlCodePoint(hint)) {
            return null;
        }
        int titleLen = title.codePointCount(0, title.length());
        if (titleLen < MIN_TITLE_CODE_POINTS || titleLen > MAX_TITLE_CODE_POINTS) {
            return null;
        }
        int hintLen = hint.codePointCount(0, hint.length());
        if (hintLen > MAX_HINT_CODE_POINTS) {
            return null;
        }
        return new NormalizedText(title, hint);
    }

    private static boolean hasControlCodePoint(String text) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (Character.isISOControl(cp)) {
                return true;
            }
            i += Character.charCount(cp);
        }
        return false;
    }

    /** 残局称号档位 0–4；称号的文字由客户端按档位取。 */
    public static int deriveHonorTier(int published, int cleared, int likes) {
        if (cleared >= 30 || (published >= 3 && likes >= 20)) {
            return 4;
        }
        if (cleared >= 15 || (published >= 1 && likes >= 5)) {
            return 3;
        }
        if (cleared >= 5 || published >= 1) {
            return 2;
        }
        return cleared >= 1 ? 1 : 0;
    }
}
