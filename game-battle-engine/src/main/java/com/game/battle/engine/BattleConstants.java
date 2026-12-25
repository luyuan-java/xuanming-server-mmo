package com.game.battle.engine;

/**
 * 回合制战斗引擎常量，逐项镜像基线 {@code cpp/libs/services/battle/constants/turn_battle_constants.h}（规格 §0.4）。
 *
 * <p>类型口径：C++ 的 {@code uint64_t} 常量用 {@code long}，{@code uint32_t} 用 {@code int}，都按无符号解释；
 * {@code double} 常量照原式书写（例如 {@link #FLEE_SPEED_FACTOR} 写成 {@code 0.01 / 12.0}，编译期求值与 C++ 逐位相同）。
 * 位枚举与 buff 类型的权威定义在实时战斗那边（基线 {@code services/scene}），这里只镜像数值，改动要两边同步。
 */
public final class BattleConstants {

    private BattleConstants() {
    }

    // ---- 时间 → 回合换算 ----

    /** 一回合等效的挂钟毫秒数：rounds = max(1, ceil(ms / 6000))（{@code constants.h:17}）；不是手动回合的等待时长。 */
    public static final long ROUND_DURATION_MS = 6000;
    /** 收集指令阶段的上限（25 秒，对齐 C++ {@code kActionTimeoutMs}），与技能 / buff 的时间换算无关。 */
    public static final long ACTION_TIMEOUT_MS = 25_000;
    /** 首领试炼手动行动收集窗口（18 秒，对齐 C++ {@code kBossTrialActionTimeoutMs}）。 */
    public static final long BOSS_TRIAL_ACTION_TIMEOUT_MS = 18_000;
    /**
     * 「本回合战斗」阶段的长度 = 出手次数（{@link TurnBattleEngine#lastActedCount()}）× 本值；客户端把这段时间平均分给每次出手来播
     * （对齐 C++ {@code kFightMsPerAct}）。
     */
    public static final long FIGHT_MS_PER_ACT = 1500;
    /** 「回合结束」阶段：看清血量、播中毒流血这类回合末结算，之后才开始收集下一回合的指令（对齐 C++ {@code kRoundEndMs}）。 */
    public static final long ROUND_END_MS = 3000;
    /** 论剑 V3 战前 15 秒明牌变阵窗口（毫秒与秒，对齐 C++ {@code kTacticalPrepTimeoutMs}）。 */
    public static final long TACTICAL_PREP_TIMEOUT_MS = 15_000;
    public static final int TACTICAL_PREP_DURATION_SECONDS = 15;
    /** 战前每队 3 禁招 + V2 1 护招（与变阵同窗口，启用禁招时窗口延长至 25 秒，对齐 C++ turn_battle_constants.h）。 */
    public static final int PREP_SKILL_BAN_SLOTS_PER_TEAM = 3;
    public static final int PREP_SKILL_PROTECT_SLOTS_PER_TEAM = 1;
    public static final long PREP_PROTECT_HASH_SALT = 0x50524F54454354L;
    public static final long TACTICAL_PREP_WITH_BAN_TIMEOUT_MS = 25_000;
    public static final int TACTICAL_PREP_WITH_BAN_DURATION_SECONDS = 25;
    /** 万法同源 · 技能克隆（3 种投票子模式常量与确定性哈希盐值，镜像 turn_battle_constants.h）。 */
    public static final int PREP_CLONE_GLOBAL_SLOTS = 4;
    public static final int PREP_CLONE_TEAM_SPLIT_SLOTS = 2;
    public static final int PREP_CLONE_SINGLE_SLOTS = 1;
    public static final long TACTICAL_PREP_CLONE_SINGLE_TIMEOUT_MS = 20_000;
    public static final int TACTICAL_PREP_CLONE_SINGLE_DURATION_SECONDS = 20;
    public static final int SKILL_CLONE_DEFAULT_MAX_ROUNDS = 16;
    public static final int SKILL_CLONE_SINGLE_DEFAULT_MAX_ROUNDS = 12;
    public static final int SKILL_CLONE_BASE_MANA_RESTORE_SKILL_ID = 10015;
    public static final int SKILL_CLONE_FALLBACK_DAMAGE_SKILL_ID = 10002;
    public static final int CLONE_POOL_MASK_GENERAL = 1;
    public static final int CLONE_POOL_MASK_SINGLE = 2;
    public static final int SKILL_CLONE_SINGLE_MAX_COOLDOWN_STORE = 2;
    public static final long PREP_CLONE_GLOBAL_HASH_SALT = 0x434C4F4E45474C42L;
    public static final long PREP_CLONE_TEAM_HASH_SALT = 0x434C4F4E45544541L;
    public static final long PREP_CLONE_SINGLE_HASH_SALT = 0x434C4F4E4553494EL;
    public static final long PREP_CLONE_FALLBACK_HASH_SALT = 0x434C4F4E4546414CL;
    /** 论剑 V4 队内一键战术标点、复盘高光徽记与连胜破势门槛（镜像 turn_battle_constants.h）。 */
    public static final int MAX_BATTLE_PINGS_PER_ROUND = 2;
    public static final int MIN_WIN_STREAK_HIGHLIGHT = 3;
    public static final int CLUTCH_COMEBACK_MIN_ESCALATION_STACKS = 2;
    public static final long CLUTCH_COMEBACK_LOW_HP_DENOMINATOR = 4L;
    public static final int HIGHLIGHT_CONTROL_MIN_COUNT = 2;
    /** 论剑 V5 临阵唤灵：正式自养竞技第 2 回合起解锁，每人整局限 1 次唤出备选灵宠（镜像 kPvpSummonPetUnlockRound）。 */
    public static final int PVP_SUMMON_PET_UNLOCK_ROUND = 2;
    /** {@code DungeonTable.time_limit} 为 0（或查不到副本行）时的回合上限（{@code constants.h:18}）。 */
    public static final int DEFAULT_MAX_ROUNDS = 300;

    // ---- 匹配模式（镜像 MatchMode；只有这两个值算 PVE，其余一律非 PVE） ----

    /** PVE 单人（{@code constants.h:22}）。 */
    public static final int MATCH_MODE_PVE_SOLO = 4;
    /** PVE 组队（{@code constants.h:23}）。 */
    public static final int MATCH_MODE_PVE_TEAM = 5;
    /** 物法易势 5V5（镜像 {@code MatchMode.MATCH_MODE_POLARITY_5V5}）。 */
    public static final int MATCH_MODE_POLARITY_5V5 = 8;
    /** 帮会全天帮战 V2 · 真人直打（镜像 {@code MatchMode.MATCH_MODE_GUILD_WAR_PVP}）。 */
    public static final int MATCH_MODE_GUILD_WAR_PVP = 9;
    /** 帮会全天帮战 V2 · 守旗阵踢馆（镜像 {@code MatchMode.MATCH_MODE_GUILD_WAR_SIEGE}）。 */
    public static final int MATCH_MODE_GUILD_WAR_SIEGE = 10;
    /** 跨服战队锦标赛（镜像 {@code MatchMode.MATCH_MODE_SEASON_TOURNAMENT}）。 */
    public static final int MATCH_MODE_SEASON_TOURNAMENT = 11;
    /** 天墉生死状一期（镜像 {@code MatchMode.MATCH_MODE_JIANGHU_DUEL}）。 */
    public static final int MATCH_MODE_JIANGHU_DUEL = 12;
    /** 万法同源 · 技能克隆（镜像 {@code MatchMode.MATCH_MODE_SKILL_CLONE}）。 */
    public static final int MATCH_MODE_SKILL_CLONE = 13;
    /** 天墉生死状默认回合上限（打满双方存活判平，镜像 {@code kJianghuDuelDefaultMaxRounds}）。 */
    public static final int JIANGHU_DUEL_DEFAULT_MAX_ROUNDS = 30;

    public static boolean isGuildWarMatchMode(int matchMode) {
        return matchMode == MATCH_MODE_GUILD_WAR_PVP || matchMode == MATCH_MODE_GUILD_WAR_SIEGE;
    }

    // ---- 首领试炼 / 轮换玩法类型（镜像 DungeonTable.boss_trial_kind） ----

    public static final int BOSS_TRIAL_KIND_NONE = 0;
    public static final int BOSS_TRIAL_KIND_BREAK_REJUV = 1;
    public static final int BOSS_TRIAL_KIND_BREAK_STANCE = 2;
    public static final int BOSS_TRIAL_KIND_BARRIER = 3;
    public static final int BOSS_TRIAL_KIND_VENOM = 4;
    public static final int BOSS_TRIAL_KIND_GUARDIAN_RESCUE = 5;
    public static final int BOSS_TRIAL_KIND_POLARITY_5V5 = 6;
    public static final int BOSS_TRIAL_KIND_FESTIVAL_BEAST = 7;
    public static final int BOSS_TRIAL_KIND_BREAK_DUAL_GUARD = 8;
    public static final int BOSS_TRIAL_KIND_PRACTICE_DUMMY = 9;
    public static final int BOSS_TRIAL_KIND_TACTICAL_PUZZLE = 10;
    public static final int BOSS_TRIAL_KIND_CHARACTER_TALE = 11;
    public static final int BOSS_TRIAL_KIND_WILD_WIND = 12;
    public static final int BOSS_TRIAL_KIND_WILD_BELL = 13;
    public static final int BOSS_TRIAL_KIND_WILD_TIDE = 14;
    public static final int BOSS_TRIAL_KIND_SKILL_CLONE_GLOBAL = 15;
    public static final int BOSS_TRIAL_KIND_SKILL_CLONE_TEAM_SPLIT = 16;
    public static final int BOSS_TRIAL_KIND_SKILL_CLONE_SINGLE = 17;

    public static int skillCloneRuleFromBossTrialKind(int kind) {
        if (kind == BOSS_TRIAL_KIND_SKILL_CLONE_GLOBAL) return 1;
        if (kind == BOSS_TRIAL_KIND_SKILL_CLONE_TEAM_SPLIT) return 2;
        if (kind == BOSS_TRIAL_KIND_SKILL_CLONE_SINGLE) return 3;
        return 0;
    }

    public static boolean isSkillCloneBossTrialKind(int kind) {
        return kind >= BOSS_TRIAL_KIND_SKILL_CLONE_GLOBAL && kind <= BOSS_TRIAL_KIND_SKILL_CLONE_SINGLE;
    }

    public static boolean isWildBossTrialKind(int kind) {
        return kind >= BOSS_TRIAL_KIND_WILD_WIND && kind <= BOSS_TRIAL_KIND_WILD_TIDE;
    }

    public static boolean isBossTrialKind(int kind) {
        return (kind >= BOSS_TRIAL_KIND_BREAK_REJUV && kind <= BOSS_TRIAL_KIND_VENOM)
                || kind == BOSS_TRIAL_KIND_BREAK_DUAL_GUARD
                || isWildBossTrialKind(kind);
    }

    /** 卷四·碧渊水宫每 2 回合交替阳钟（R1-2/5-6/...）与阴鼓（R3-4/7-8/...）。 */
    public static boolean isWildBellYangRound(int roundIndex) {
        int block = Integer.divideUnsigned(roundIndex != 0 ? roundIndex - 1 : 0, 2);
        return Integer.remainderUnsigned(block, 2) == 0;
    }

    /** 卷四·月汐湾每 2 回合交替涨潮（R1-2/5-6/...）与退潮（R3-4/7-8/...）。 */
    public static boolean isWildTideEbbRound(int roundIndex) {
        int block = Integer.divideUnsigned(roundIndex != 0 ? roundIndex - 1 : 0, 2);
        return Integer.remainderUnsigned(block, 2) == 1;
    }

    public static boolean isPracticeDummyKind(int kind) {
        return kind == BOSS_TRIAL_KIND_PRACTICE_DUMMY;
    }

    public static boolean isNpcIsolatedEncounterKind(int kind) {
        return kind >= BOSS_TRIAL_KIND_PRACTICE_DUMMY && kind <= BOSS_TRIAL_KIND_CHARACTER_TALE;
    }

    public static boolean allowsOptionalFreePresetKind(int kind) {
        return kind == BOSS_TRIAL_KIND_TACTICAL_PUZZLE || kind == BOSS_TRIAL_KIND_CHARACTER_TALE;
    }

    public static boolean isBossTrialOrRescueKind(int kind) {
        return isBossTrialKind(kind) || kind == BOSS_TRIAL_KIND_GUARDIAN_RESCUE;
    }

    public static boolean isBossStanceTrialKind(int kind) {
        return kind == BOSS_TRIAL_KIND_BREAK_STANCE || kind == BOSS_TRIAL_KIND_BREAK_DUAL_GUARD;
    }

    public static boolean isBossRejuvTrialKind(int kind) {
        return kind == BOSS_TRIAL_KIND_BREAK_REJUV || kind == BOSS_TRIAL_KIND_BREAK_DUAL_GUARD;
    }

    // ---- 首领试炼 V2 怪物角色定位 ID、核心标尺与机制事件（镜像 turn_battle_constants.h） ----

    public static final int BOSS_TRIAL_MONSTER_GUARD_REJUV = 102;
    public static final int BOSS_TRIAL_MONSTER_GUARD_STANCE = 103;
    public static final int BOSS_TRIAL_MONSTER_SUPPORT_BREAKER = 109;
    public static final int BOSS_TRIAL_MONSTER_SUPPORT_DRUMMER = 110;

    public static final long BOSS_TRIAL_SPLASH_KEEP_PCT = 60L;
    public static final int BOSS_EXPOSED_FULL_PCT = 35;
    public static final int BOSS_EXPOSED_PARTIAL_PCT = 20;
    public static final int BOSS_PHASE_TWO_VULN_PCT = 15;
    public static final int BOSS_MOMENTUM_MAX_STACKS = 3;
    public static final int BOSS_MOMENTUM_PER_STACK_PCT = 12;
    public static final long BOSS_HEAL_BACKLASH_PCT = 6L;
    public static final long BOSS_DRUMMER_DEATH_SHOCK_PCT = 4L;
    public static final long BOSS_DUAL_GUARD_HP_KEEP_PCT = 75L;

    /** 困难档首领试炼在入场等级缩放之上再乘的气血 / 力量百分比（{@code kBossTrialHardHealthPct} / {@code kBossTrialHardStrengthPct}）。 */
    public static final int BOSS_TRIAL_HARD_HEALTH_PCT = 135;
    public static final int BOSS_TRIAL_HARD_STRENGTH_PCT = 120;
    /**
     * 怪物按入场等级缩放的锚点 {等级, 气血 %, 力量 %}（{@code kEntryLevelScales}）：只作用于
     * {@code Dungeon.scale_by_entry_level = 1} 的副本，Monster 表的数值是 15 级普通档的基准。
     */
    private static final int[][] ENTRY_LEVEL_SCALES = {
            {1, 5, 8}, {5, 30, 30}, {9, 50, 54}, {10, 70, 70}, {15, 100, 100},
            {20, 143, 130}, {30, 221, 190}, {45, 343, 275}, {60, 473, 370}, {85, 680, 520}};

    /** 锚点间整数线性插值；低于首个锚点按首个算，高于末个锚点按末个算（{@code EntryLevelScalePct}）。 */
    public static int entryLevelScalePct(int level, boolean health) {
        int column = health ? 1 : 2;
        if (Integer.compareUnsigned(level, ENTRY_LEVEL_SCALES[0][0]) <= 0) {
            return ENTRY_LEVEL_SCALES[0][column];
        }
        for (int i = 1; i < ENTRY_LEVEL_SCALES.length; i++) {
            int[] lo = ENTRY_LEVEL_SCALES[i - 1];
            int[] hi = ENTRY_LEVEL_SCALES[i];
            if (Integer.compareUnsigned(level, hi[0]) <= 0) {
                return lo[column] + (hi[column] - lo[column]) * (level - lo[0]) / (hi[0] - lo[0]);
            }
        }
        return ENTRY_LEVEL_SCALES[ENTRY_LEVEL_SCALES.length - 1][column];
    }

    public static final int BOSS_MECHANIC_CLEAVE_PARRY_EXPOSE = 1;
    public static final int BOSS_MECHANIC_HEAL_BACKLASH = 2;
    public static final int BOSS_MECHANIC_STANCE_BREAK = 3;
    public static final int BOSS_MECHANIC_SUPPORT_SHOCK = 4;
    public static final int BOSS_MECHANIC_PHASE_TWO_ENRAGE = 5;
    public static final int BOSS_MECHANIC_MOMENTUM_GAIN = 6;
    public static final int BOSS_MECHANIC_BREAKER_SUNDER = 7;
    public static final int BOSS_MECHANIC_REJUV_CLEANSE = 8;
    public static final int BOSS_MECHANIC_ANTI_HEAL_DISHEARTEN = 9;
    public static final int BOSS_MECHANIC_WEEKLY_AFFIX_TRIGGER = 10;

    // ---- 首领 / 护卫公开预告意图与状态 ----

    public static final int TELEGRAPH_KIND_SLOW_CLEAVE = 1;
    public static final int TELEGRAPH_KIND_GUARD_HEAL = 2;
    public static final int TELEGRAPH_KIND_GUARD_STANCE_PHYS = 3;
    public static final int TELEGRAPH_KIND_GUARD_STANCE_MAGIC = 4;
    public static final int TELEGRAPH_KIND_GUARD_SHIELD = 5;
    public static final int TELEGRAPH_KIND_GUARD_BIND = 6;
    public static final int TELEGRAPH_KIND_BOSS_MAGIC_STRIKE = 7;
    public static final int TELEGRAPH_KIND_BOSS_VENOM_AOE = 8;
    public static final int TELEGRAPH_KIND_FESTIVAL_HEAVY_STRIKE = 9;
    public static final int TELEGRAPH_KIND_WILD_WIND_GUST = 10;

    public static final int TELEGRAPH_STATUS_UPCOMING = 1;
    public static final int TELEGRAPH_STATUS_EXECUTING = 2;
    public static final int TELEGRAPH_STATUS_EXECUTED = 3;
    public static final int TELEGRAPH_STATUS_CANCELLED_BY_CONTROL = 4;
    public static final int TELEGRAPH_STATUS_CANCELLED_TARGET_INVALID = 5;

    /** 正式论剑排位未显式配 round_limit 时的默认逻辑回合上限。 */
    public static final int RANKED_DEFAULT_MAX_ROUNDS = 20;
    /**
     * 帮会全天帮战 V2：20 回合打满判平；「决胜煞气」每层增伤 +15%、疗盾 -15%，第几回合起由 {@code GuildWarRule.frenzy_start_round} 定，
     * 开战时冻结进 {@code GuildWarBattleContext}（镜像 turn_battle_constants.h）。
     */
    public static final int GUILD_WAR_DEFAULT_MAX_ROUNDS = 20;
    public static final int GUILD_WAR_ESCALATION_STEP_PCT = 15;
    /** 物法易势 5V5 默认逻辑回合上限与强势增伤分数（×115/100）。 */
    public static final int POLARITY_DEFAULT_MAX_ROUNDS = 16;
    public static final long POLARITY_DAMAGE_NUM = 115L;
    public static final long POLARITY_DAMAGE_DEN = 100L;

    // ---- 竞技 PVP 凝锋、战意渐盛与延迟投降（V2，镜像 turn_battle_constants.h） ----

    /** 竞技 PVP 多目标直接伤害技能目标不满时，显式选定主目标额外伤害（×120/100）。 */
    public static final long PRIMARY_TARGET_FOCUS_NUM = 120L;
    public static final long PRIMARY_TARGET_FOCUS_DEN = 100L;
    /** 战意渐盛触发条件：回合上限 >= 10 时于最后 7 回合启动（maxRounds - 7，含）。 */
    public static final int ESCALATION_MIN_ROUND_LIMIT = 10;
    public static final int ESCALATION_TAIL_ROUNDS = 7;
    /** 战意渐盛每层伤害 +10%、治疗与新护盾 -10%（最低保留 20%）。 */
    public static final int ESCALATION_STEP_PCT = 10;
    public static final long ESCALATION_SUPPORT_FLOOR_PCT = 20L;
    /** PVP 投降第 5 回合解锁、否决冷却 3 回合、超时冷却 2 回合、连续 2 回合未手动挂机不计入表决门槛。 */
    public static final int PVP_SURRENDER_UNLOCK_ROUND = 5;
    public static final int PVP_SURRENDER_REJECT_COOLDOWN_ROUNDS = 3;
    public static final int PVP_SURRENDER_EXPIRE_COOLDOWN_ROUNDS = 2;
    public static final int PVP_SURRENDER_IDLE_EXCLUDE_ROUNDS = 2;

    // ---- 队伍上限 ----

    /** 每队玩家数上限；只统计 {@code team_index <= 1} 的快照，宝宝不计（{@code constants.h:30}）。 */
    public static final int MAX_BATTLE_TEAM_SIZE = 5;
    /** PVE 按人数放大后的怪物上限，和客户端每侧十个阵位一致。 */
    public static final int MAX_SCALED_PVE_MONSTERS = 10;

    // ---- 技能类型位号（SkillTable.skill_type 存的是位号，不是掩码；SkillPermission.skill_type 按位号平铺） ----

    public static final int SKILL_TYPE_BIT_PASSIVE = 0;
    public static final int SKILL_TYPE_BIT_GENERAL = 1;
    public static final int SKILL_TYPE_BIT_CHANNEL = 2;
    public static final int SKILL_TYPE_BIT_TOGGLE = 3;
    public static final int SKILL_TYPE_BIT_ACTIVATE = 4;
    public static final int SKILL_TYPE_BIT_BASIC_ATTACK = 5;

    // ---- 目标模式掩码（SkillTable.targeting_mode 存位号，比较的是 1 << 位号） ----

    public static final int TARGETING_NO_TARGET_REQUIRED = 1 << 0;
    public static final int TARGETING_TARGETED_SKILL = 1 << 1;
    public static final int TARGETING_AREA_OF_EFFECT = 1 << 2;

    // ---- buff 类型（BuffTable.buff_type） ----

    public static final int BUFF_TYPE_STUN = 30;
    public static final int BUFF_TYPE_SILENCE = 31;
    /** 无敌：直接伤害、中毒与灼烧都归零。 */
    public static final int BUFF_TYPE_INVINCIBILITY = 32;
    /** 引擎从不引用（基线无效果，规格 §11.1 第 5 条）。 */
    public static final int BUFF_TYPE_IMMUNITY = 34;
    public static final int BUFF_TYPE_DISPEL = 35;
    /** 下一次普攻：附伤与子效果在下次普攻首段落血前触发，触发后移除。 */
    public static final int BUFF_TYPE_NEXT_BASIC_ATTACK = 36;
    public static final int BUFF_TYPE_HEALTH_REGENERATION = 40;
    /** 引擎从不引用（基线无效果，规格 §11.1 第 5 条）。 */
    public static final int BUFF_TYPE_MANA_REGENERATION = 41;
    public static final int BUFF_TYPE_HEALTH_REGENERATION_BASED_ON_LOST_HEALTH = 42;
    public static final int BUFF_TYPE_POISON = 50;
    public static final int BUFF_TYPE_BURN = 51;
    public static final int BUFF_TYPE_FREEZE = 52;

    // ---- 战斗状态（SkillPermission 的行 id） ----

    /** 沉默（{@code constants.h:70}）。 */
    public static final int COMBAT_STATE_SILENCE = 1;

    // ---- 回合规则 ----

    /** 普攻的基础伤害（普攻没有 SkillTable 行，{@code constants.h:76}）。 */
    public static final double BASIC_ATTACK_BASE_DAMAGE = 10.0;
    /** 装备 D3 / D5 / D6：连击只追加一段，反震按实扣，必杀倍率保持旧值。 */
    public static final int MAX_COMBO_EXTRA_HITS = 1;
    public static final int COMBO_DAMAGE_PERCENT = 50;
    public static final int REFLECT_DAMAGE_PERCENT = 50;
    public static final double CRITICAL_DAMAGE_MULTIPLIER = 2.0;
    /**
     * 非 PVE 对局里直接伤害（普攻 / 技能）再乘的系数（{@code kPvpDamageScale}，第四轮 0.3 → 0.25）。
     * 持续伤害只有按攻击等属性折算的（{@code Buff.value_basis} 非 0）乘它，表里写死的固定值不乘。
     */
    public static final double PVP_DAMAGE_SCALE = 0.25;
    /**
     * 对人战行动控制（状态 1..6）的目标上限：缺省 1 个，每侧都有 3 名及以上玩家时 2 个；打怪不限
     * （{@code kPvpActionControlTargetCap} / {@code kPvpTeamActionControlTargetCap} / {@code kPvpTeamActionControlMinPlayersPerSide}）。
     */
    public static final int PVP_ACTION_CONTROL_TARGET_CAP = 1;
    public static final int PVP_TEAM_ACTION_CONTROL_TARGET_CAP = 2;
    public static final int PVP_TEAM_ACTION_CONTROL_MIN_PLAYERS_PER_SIDE = 3;
    /** 对人战行动控制的命中系数，乘在 5%~85% 夹取之后（{@code kPvpActionControlChanceFactor}）；打怪不乘。 */
    public static final double PVP_ACTION_CONTROL_CHANCE_FACTOR = 0.8;
    /**
     * 控制递减：同一玩家 / 宝宝再中敌方行动控制（六种算一类）时的命中系数，第 4 次起免疫；距上次中控满 3 回合清零。
     * 怪物不吃递减，中毒不算（{@code kControlDiminishFactors} / {@code kControlDiminishResetRounds}）。
     */
    static final double[] CONTROL_DIMINISH_FACTORS = {1.0, 0.5, 0.25, 0.0};
    public static final int CONTROL_DIMINISH_RESET_ROUNDS = 3;
    /** 逃跑基础成功率（{@code constants.h:89}）。 */
    public static final double FLEE_BASE_CHANCE = 0.5;
    /** 逃跑速度差系数；照 C++ 原式书写，值为 {@code 8.333333333333334E-4}（{@code constants.h:90}）。 */
    public static final double FLEE_SPEED_FACTOR = 0.01 / 12.0;
    public static final double FLEE_MIN_CHANCE = 0.05;
    public static final double FLEE_MAX_CHANCE = 0.95;
    /** PVP 每人每场道具使用上限；PVE 不限（{@code constants.h:104}）。 */
    public static final int MAX_ITEM_USES_PER_BATTLE_PVP = 5;
    /** 子 buff 递归深度上限：判定是 {@code depth > 8}，深度 0..8 共 9 层都生效（{@code constants.h:107}）。 */
    public static final int MAX_SUB_BUFF_DEPTH = 8;
    /** 基础命中率（百分比）；≥ 100 时命中判定短路、不耗随机数（{@code constants.h:116}）。 */
    public static final int BASE_HIT_RATE = 100;
    /** SkillTable.cost_resource 里表示法力的资源 id；其余资源 id 忽略（{@code constants.h:121}）。 */
    public static final int SKILL_COST_RESOURCE_MANA = 1;
    /** 每队前排人数（基线只出现在注释里，{@code constants.h:125}）。 */
    public static final int FORMATION_FRONT_ROW_SIZE = 5;

    // ---- 局内 actor_id 命名空间（{@code constants.h:130-142}） ----

    /**
     * 引擎局内号的标志位（bit63）。玩家直接用 player_id（必须 &lt; 2^63，开局时强制）；怪物与宝宝用带此标志的局内序号，
     * 所以它们的 actor_id 在 {@code long} 里是负数，比较 / 排序 / 取模一律按无符号。
     */
    public static final long ENGINE_LOCAL_ACTOR_ID_FLAG = 1L << 63;
    /** 怪物局内 actor_id 起始值 {@code 0x8000000100000000}。 */
    public static final long MONSTER_ACTOR_ID_BASE = ENGINE_LOCAL_ACTOR_ID_FLAG | (1L << 32);
    /** 宝宝局内 actor_id 起始值 {@code 0x8000000200000000}。 */
    public static final long PET_ACTOR_ID_BASE = ENGINE_LOCAL_ACTOR_ID_FLAG | (2L << 32);

    // ---- 怪物默认属性（查不到 MonsterTable 行，或行的 health 为 0 时用；{@code constants.h:143-148}） ----

    public static final long MONSTER_DEFAULT_HEALTH = 300;
    public static final long MONSTER_DEFAULT_STRENGTH = 5;
    public static final long MONSTER_DEFAULT_ARMOR = 24;
    public static final long MONSTER_DEFAULT_RESISTANCE = 0;
    public static final long MONSTER_DEFAULT_CRIT_CHANCE = 0;
    public static final long MONSTER_DEFAULT_SPEED = 60;
}
