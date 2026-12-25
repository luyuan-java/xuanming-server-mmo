package com.game.battle.engine;

import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.TacticalPuzzleBattleContext;
import com.game.proto.TacticalPuzzleEnemySpec;
import com.game.proto.TacticalPuzzleSpec;

/**
 * 万象残局坊（UGC 回合解谜工坊 V1）共享白名单规则与确定性数值工具。
 * 与 C++ {@code tactical_puzzle_rules.h}、Go {@code puzzle/spec.go}、Unity {@code TacticalPuzzleModels} 四端逐项同源。
 */
public final class TacticalPuzzleRules {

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

    public static final int SHIELD_BUFF_ID = 100400;
    public static final int DEBUFF_ATK_DOWN_BUFF_ID = 100031;
    public static final int DEBUFF_DEF_DOWN_BUFF_ID = 130051;
    public static final int DEBUFF_POISON_BUFF_ID = 100190;
    public static final int BUFF_DEF_UP_BUFF_ID = 100140;
    public static final int BUFF_SPD_UP_BUFF_ID = 100160;
    public static final int BUFF_DMG_UP_BUFF_ID = 100250;
    public static final int BUFF_REFLECT_BUFF_ID = 110070;
    public static final int POISON_MAX_HP_PCT = 8;

    private TacticalPuzzleRules() {
    }

    public static int playerDebuffTableId(int kind) {
        return switch (kind) {
            case 1 -> DEBUFF_ATK_DOWN_BUFF_ID;
            case 2 -> DEBUFF_DEF_DOWN_BUFF_ID;
            case 3 -> DEBUFF_POISON_BUFF_ID;
            default -> 0;
        };
    }

    public static int enemyBuffTableId(int kind) {
        return switch (kind) {
            case 1 -> BUFF_DEF_UP_BUFF_ID;
            case 2 -> BUFF_SPD_UP_BUFF_ID;
            case 3 -> BUFF_DMG_UP_BUFF_ID;
            case 4 -> BUFF_REFLECT_BUFF_ID;
            default -> 0;
        };
    }

    public static long scalePct(long baseValue, int pct) {
        long scaled = (baseValue * Integer.toUnsignedLong(pct)) / 100L;
        return Math.max(1L, scaled);
    }

    public static long applySpeedDelta(long baseSpeed, int deltaPct) {
        int clamped = Math.max(MIN_SPEED_DELTA_PCT, Math.min(MAX_SPEED_DELTA_PCT, deltaPct));
        long scaled = (baseSpeed * (100L + clamped)) / 100L;
        return Math.max(1L, scaled);
    }

    public static boolean isValidSpec(TacticalPuzzleSpec spec) {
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

    /**
     * 破局者本人或其灵宠是否带着某招。快照由 scene 按 RankedPreset 表填好（追击等被动也在 skill_ranks 里），所以直接看快照，
     * 不在引擎里另抄一份预设技能：抄了，预设一改就对不上。
     */
    private static boolean solverCarriesSkill(BattlePlayerSnapshot solver, int skillId) {
        return solver.containsSkillRanks(skillId)
                || solver.getPetsList().stream().anyMatch(pet -> pet.containsSkillRanks(skillId));
    }

    /** @param solver 本局唯一的破局者快照；禁招（0 = 不禁）只能选这份快照里带着的技能 */
    public static boolean isValidContext(TacticalPuzzleBattleContext ctx, BattlePlayerSnapshot solver) {
        return ctx.getPuzzleId() != 0L
                && ctx.getSpecRevision() != 0
                && ctx.hasSpec()
                && isValidSpec(ctx.getSpec())
                && (ctx.getSpec().getBannedSkillId() == 0 || solverCarriesSkill(solver, ctx.getSpec().getBannedSkillId()));
    }
}
