package com.game.battle.engine;

import com.game.common.combatai.BehaviorTree;
import com.game.common.combatai.BehaviorTree.Status;
import com.game.common.combatai.BehaviorTree.TreeDef;
import com.game.common.combatai.Hfsm;
import com.game.common.combatai.Hfsm.EventOutcome;
import com.game.common.combatai.Hfsm.StateConfig;
import com.game.common.combatai.MonsterUtilityAi;
import com.game.common.combatai.MonsterUtilityAi.LinearModel;
import com.game.common.combatai.MonsterUtilityAi.PairwiseSample;
import com.game.common.combatai.MonsterUtilityAi.TrainConfig;
import com.game.common.combatai.MonsterUtilityAi.TrainResult;
import com.game.proto.BattleAction;
import com.game.proto.eBattleActionType;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 副本怪物类玩家智能决策模块（纯确定性、零随机数、零挂钟、无日志，与 C++ {@code turnbattle::DungeonMonsterAiController}
 * 逐项对齐）。
 *
 * <ol>
 *   <li>Boss 宏观阶段（{@link Hfsm}）：{@code ROOT -> COMBAT -> { OPENING / ENRAGE / DESPERATE }} 与 {@code DEAD}；
 *       阶段切换走 LCA，共享父态 {@code COMBAT} 不重复退出重入。</li>
 *   <li>战术行为树（{@link BehaviorTree}）：全进程共享一份不可变拓扑 {@link TreeDef}，每只怪仅持轻量 {@link BehaviorTree.State}
 *       （冷却按回合号确定性判定）。</li>
 *   <li>类玩家效用打分（{@link LinearModel} + 拟人修正）：叠加性格画像、短期记忆反套路（后台奶妈/连防龟缩/主核输出）、
 *       小队协同黑板、集火黏性、防技能机械复读、Top-2 确定性微扰动（零消耗战斗主 RNG）与慢脑限幅指令。</li>
 * </ol>
 */
public final class DungeonMonsterAi {

    public static final int FEATURE_COUNT = 6;
    public static final int MAX_DIRECTOR_WEIGHT_DELTA = 4000;
    public static final int MIN_DIRECTOR_TTL_ROUNDS = 1;
    public static final int MAX_DIRECTOR_TTL_ROUNDS = 5;
    public static final int MAX_DIRECTOR_CALLOUT_BYTES = 96;

    /** 目标已损失气血万分比（0..10000）。 */
    public static final int FEATURE_TARGET_MISSING_HP = 0;
    /** 目标尚未被控（眩晕 / 沉默 / 冰冻）为 10000，否则 0。 */
    public static final int FEATURE_TARGET_UNCONTROLLED = 1;
    /** 目标速度 / 压制威胁度万分比（0..10000）。 */
    public static final int FEATURE_TARGET_THREAT = 2;
    /** 本候选为技能施放为 10000，普攻为 0。 */
    public static final int FEATURE_IS_SKILL = 3;
    /** Boss 阶段紧迫度：Opening=0, Enrage=5000, Desperate=10000。 */
    public static final int FEATURE_PHASE_URGENCY = 4;
    /** 目标是玩家（10000）vs 宠物（3000）。 */
    public static final int FEATURE_TARGET_IS_PLAYER = 5;

    private static final int BB_DEFEND_COOLDOWN_READY_ROUND = 1;
    private static final int EVENT_DIE = 1;
    private static final int CONTROL_OVERLAP_PENALTY_WEIGHT = 3500;
    private static final int PREFERRED_TARGET_BONUS_WEIGHT = 3000;
    private static final int OVER_FOCUS_PENALTY_WEIGHT = 1800;
    private static final long HUMAN_IMPERFECTION_HASH_SALT = 0x48554D414E414931L;

    private DungeonMonsterAi() {
    }

    public enum BossPhaseId {
        ROOT(0, "root"),
        COMBAT(1, "combat"),
        OPENING(2, "opening"),
        ENRAGE(3, "enrage"),
        DESPERATE(4, "desperate"),
        DEAD(5, "dead");

        private final int id;
        private final String wireName;

        BossPhaseId(int id, String wireName) {
            this.id = id;
            this.wireName = wireName;
        }

        public int id() {
            return id;
        }

        public String wireName() {
            return wireName;
        }

        static BossPhaseId fromId(int id) {
            return switch (id) {
                case 0 -> ROOT;
                case 1 -> COMBAT;
                case 2 -> OPENING;
                case 3 -> ENRAGE;
                case 4 -> DESPERATE;
                case 5 -> DEAD;
                default -> OPENING;
            };
        }
    }

    /** 5 种差异化类玩家性格画像，与 C++ {@code MonsterAiArchetype} 逐项对齐。 */
    public enum Archetype {
        BALANCED("balanced", 6000, 3000, 2500, 3, new int[] {0, 0, 0, 0, 0, 0},
                1200, 2200, 1800, 1600, 1400, 1600, 1400, 3200),
        ASSASSIN("assassin", 6500, 2800, 1800, 4, new int[] {2600, 400, 800, 600, 500, 1200},
                1000, 3000, 1600, 2000, 1800, 1400, 1200, 4500),
        DISRUPTOR("disruptor", 6200, 3200, 2600, 3, new int[] {-400, 2800, 2600, 1400, 400, 1000},
                1400, 2600, 2400, 1800, 1200, 1500, 1800, 2800),
        TACTICIAN("tactician", 6500, 3500, 3000, 3, new int[] {800, 1200, 1400, 800, 800, 1000},
                1500, 3200, 2600, 2800, 2000, 2400, 2200, 3600),
        BERSERKER("berserker", 7000, 3500, 1200, 5, new int[] {1400, 0, 1200, 2200, 2000, 800},
                1800, 1400, 2200, 1000, 1200, 1200, 900, 3800);

        private final String wireName;
        final int enrageHpPermyriad;
        final int desperateHpPermyriad;
        final int emergencyDefendHpPermyriad;
        final int defendCooldownRounds;
        final int[] featureWeightBoosts;
        final int humanImperfectionPermyriad;
        final int healerHateWeight;
        final int damageThreatWeight;
        final int defendCounterPenalty;
        final int focusStickinessBonus;
        final int squadAssistBonus;
        final int repeatSkillPenalty;
        final int lethalBonus;

        Archetype(String wireName, int enrageHpPermyriad, int desperateHpPermyriad,
                  int emergencyDefendHpPermyriad, int defendCooldownRounds, int[] featureWeightBoosts,
                  int humanImperfectionPermyriad, int healerHateWeight, int damageThreatWeight,
                  int defendCounterPenalty, int focusStickinessBonus, int squadAssistBonus,
                  int repeatSkillPenalty, int lethalBonus) {
            this.wireName = wireName;
            this.enrageHpPermyriad = enrageHpPermyriad;
            this.desperateHpPermyriad = desperateHpPermyriad;
            this.emergencyDefendHpPermyriad = emergencyDefendHpPermyriad;
            this.defendCooldownRounds = defendCooldownRounds;
            this.featureWeightBoosts = featureWeightBoosts;
            this.humanImperfectionPermyriad = humanImperfectionPermyriad;
            this.healerHateWeight = healerHateWeight;
            this.damageThreatWeight = damageThreatWeight;
            this.defendCounterPenalty = defendCounterPenalty;
            this.focusStickinessBonus = focusStickinessBonus;
            this.squadAssistBonus = squadAssistBonus;
            this.repeatSkillPenalty = repeatSkillPenalty;
            this.lethalBonus = lethalBonus;
        }

        public String wireName() {
            return wireName;
        }
    }

    /** 慢脑宏观战术姿态，与 C++ {@code MonsterAiStance} 逐项对齐。 */
    public enum Stance {
        NONE("none"),
        HUNT_HEALER("hunt_healer"),
        BURST_LOW_HP("burst_low_hp"),
        DISRUPT_CARRY("disrupt_carry"),
        FORTIFY("fortify"),
        PRESSURE_ALL("pressure_all");

        private final String wireName;

        Stance(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static Optional<Stance> parse(String text) {
            if (text == null || text.isBlank()) {
                return Optional.empty();
            }
            String lower = text.trim().toLowerCase(Locale.ROOT);
            for (Stance s : values()) {
                if (s.wireName.equals(lower)) {
                    return Optional.of(s);
                }
            }
            return Optional.empty();
        }
    }

    /** 慢脑导演下发的纯值策略指令（不可变、可回放、零网络）。 */
    public record DirectorDirective(
            int issuedRound,
            int expectedPhase,
            int ttlRounds,
            Stance stance,
            long preferredTargetId,
            int focusLowHpDelta,
            int focusHealerDelta,
            int focusThreatDelta,
            int skillBiasDelta,
            int defendBiasDelta,
            String callout) {
        public DirectorDirective {
            stance = stance == null ? Stance.NONE : stance;
            callout = callout == null ? "" : callout;
        }
    }

    /** 发给慢脑导演的脱敏敌方目标态势摘要。 */
    public record EnemyTargetDigest(
            long actorId,
            boolean isPlayer,
            int hpPermyriad,
            boolean controlled,
            int defendStreak,
            int healerScore,
            int damageScore) {
    }

    /** 发给慢脑导演的脱敏公开局势摘要（绝不泄露玩家装备概率或秘密冷却）。 */
    public record TacticalSummary(
            long battleId,
            int roundIndex,
            long bossActorId,
            int bossTableId,
            BossPhaseId bossPhase,
            int bossHpPermyriad,
            Archetype bossArchetype,
            int aliveMonsterCount,
            int aliveEnemyCount,
            Stance activeStance,
            List<Integer> bossSkillIds,
            List<EnemyTargetDigest> enemies) {
        public TacticalSummary {
            bossPhase = bossPhase == null ? BossPhaseId.OPENING : bossPhase;
            bossArchetype = bossArchetype == null ? Archetype.BALANCED : bossArchetype;
            activeStance = activeStance == null ? Stance.NONE : activeStance;
            bossSkillIds = bossSkillIds == null ? List.of() : List.copyOf(bossSkillIds);
            enemies = enemies == null ? List.of() : List.copyOf(enemies);
        }
    }

    /** 清洗并按 UTF-8 码点边界安全截断战术喊话文本（与 C++ SanitizeDirectorCallout 同口径）。 */
    public static String sanitizeDirectorCallout(String raw, int maxBytes) {
        if (raw == null || raw.isEmpty() || maxBytes <= 0) {
            return "";
        }
        StringBuilder cleaned = new StringBuilder(Math.min(raw.length(), maxBytes));
        boolean lastSpace = true;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch == '\r' || ch == '\n' || ch == '\t' || ch == ' ') {
                if (!lastSpace) {
                    cleaned.append(' ');
                    lastSpace = true;
                }
                continue;
            }
            if (ch < 0x20 || ch == 0x7F) {
                continue;
            }
            cleaned.append(ch);
            lastSpace = false;
        }
        int end = cleaned.length();
        while (end > 0 && cleaned.charAt(end - 1) == ' ') {
            end--;
        }
        String trimmed = cleaned.substring(0, end);
        byte[] bytes = trimmed.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return trimmed;
        }
        int cut = maxBytes;
        while (cut > 0 && (bytes[cut] & 0xC0) == 0x80) {
            cut--;
        }
        String truncated = new String(bytes, 0, cut, StandardCharsets.UTF_8);
        int tEnd = truncated.length();
        while (tEnd > 0 && truncated.charAt(tEnd - 1) == ' ') {
            tEnd--;
        }
        return truncated.substring(0, tEnd);
    }

    /** 对外部/慢脑传入指令执行严格清洗与硬限幅（幂等纯函数）。 */
    public static DirectorDirective sanitizeAndClampDirective(DirectorDirective raw) {
        Objects.requireNonNull(raw, "raw");
        int ttl = clamp(raw.ttlRounds(), MIN_DIRECTOR_TTL_ROUNDS, MAX_DIRECTOR_TTL_ROUNDS);
        Stance stance = raw.stance() == null ? Stance.NONE : raw.stance();
        return new DirectorDirective(
                raw.issuedRound(),
                raw.expectedPhase(),
                ttl,
                stance,
                raw.preferredTargetId(),
                clamp(raw.focusLowHpDelta(), -MAX_DIRECTOR_WEIGHT_DELTA, MAX_DIRECTOR_WEIGHT_DELTA),
                clamp(raw.focusHealerDelta(), -MAX_DIRECTOR_WEIGHT_DELTA, MAX_DIRECTOR_WEIGHT_DELTA),
                clamp(raw.focusThreatDelta(), -MAX_DIRECTOR_WEIGHT_DELTA, MAX_DIRECTOR_WEIGHT_DELTA),
                clamp(raw.skillBiasDelta(), -MAX_DIRECTOR_WEIGHT_DELTA, MAX_DIRECTOR_WEIGHT_DELTA),
                clamp(raw.defendBiasDelta(), -MAX_DIRECTOR_WEIGHT_DELTA, MAX_DIRECTOR_WEIGHT_DELTA),
                sanitizeDirectorCallout(raw.callout(), MAX_DIRECTOR_CALLOUT_BYTES));
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static long clampLong(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    private static long splitMix64(long x) {
        x += 0x9E3779B97F4A7C15L;
        x = (x ^ (x >>> 30)) * 0xBF58476D1CE4E5B9L;
        x = (x ^ (x >>> 27)) * 0x94D049BB133111EBL;
        return x ^ (x >>> 31);
    }

    /** 副本怪物 AI 配置（不可变值对象，兼容既有 6 参构造与类玩家完整构造）。 */
    public record Profile(
            int enrageHpPermyriad,
            int desperateHpPermyriad,
            int emergencyDefendHpPermyriad,
            int defendCooldownRounds,
            List<Integer> monsterSkillIds,
            LinearModel utilityModel,
            Archetype archetype,
            int humanImperfectionPermyriad,
            int healerHateWeight,
            int damageThreatWeight,
            int defendCounterPenalty,
            int focusStickinessBonus,
            int squadAssistBonus,
            int repeatSkillPenalty,
            int lethalBonus) {

        public Profile(int enrageHpPermyriad, int desperateHpPermyriad,
                       int emergencyDefendHpPermyriad, int defendCooldownRounds,
                       List<Integer> monsterSkillIds, LinearModel utilityModel) {
            this(enrageHpPermyriad, desperateHpPermyriad, emergencyDefendHpPermyriad, defendCooldownRounds,
                    monsterSkillIds, utilityModel, Archetype.BALANCED, 0, 0, 0, 0, 0, 0, 0, 0);
        }

        public Profile {
            monsterSkillIds = monsterSkillIds == null ? List.of() : List.copyOf(monsterSkillIds);
            utilityModel = utilityModel == null ? new LinearModel(new int[FEATURE_COUNT], 0) : utilityModel;
            archetype = archetype == null ? Archetype.BALANCED : archetype;
        }

        public static Profile defaults() {
            return new Profile(6000, 3000, 2500, 3, List.of(), new LinearModel(new int[FEATURE_COUNT], 0));
        }

        public Profile withMonsterSkillIds(List<Integer> skillIds) {
            return new Profile(enrageHpPermyriad, desperateHpPermyriad, emergencyDefendHpPermyriad,
                    defendCooldownRounds, skillIds, utilityModel, archetype, humanImperfectionPermyriad,
                    healerHateWeight, damageThreatWeight, defendCounterPenalty, focusStickinessBonus,
                    squadAssistBonus, repeatSkillPenalty, lethalBonus);
        }

        public Profile withThresholds(int enrageHp, int desperateHp, int emergencyDefendHp, int defendCooldownRounds) {
            return new Profile(enrageHp, desperateHp, emergencyDefendHp, defendCooldownRounds,
                    monsterSkillIds, utilityModel, archetype, humanImperfectionPermyriad,
                    healerHateWeight, damageThreatWeight, defendCounterPenalty, focusStickinessBonus,
                    squadAssistBonus, repeatSkillPenalty, lethalBonus);
        }

        public Profile withUtilityModel(LinearModel model) {
            return new Profile(enrageHpPermyriad, desperateHpPermyriad, emergencyDefendHpPermyriad,
                    defendCooldownRounds, monsterSkillIds, model, archetype, humanImperfectionPermyriad,
                    healerHateWeight, damageThreatWeight, defendCounterPenalty, focusStickinessBonus,
                    squadAssistBonus, repeatSkillPenalty, lethalBonus);
        }

        public Profile withHumanImperfectionPermyriad(int margin) {
            return new Profile(enrageHpPermyriad, desperateHpPermyriad, emergencyDefendHpPermyriad,
                    defendCooldownRounds, monsterSkillIds, utilityModel, archetype, margin,
                    healerHateWeight, damageThreatWeight, defendCounterPenalty, focusStickinessBonus,
                    squadAssistBonus, repeatSkillPenalty, lethalBonus);
        }
    }

    public record Candidate(
            BattleAction action,
            int formationSlot,
            int[] features,
            int targetHealerScore,
            int targetDamageScore,
            int targetDefendStreak,
            boolean isControlSkill,
            boolean likelyLethal) {

        public Candidate(BattleAction action, int formationSlot, int[] features) {
            this(action, formationSlot, features, 0, 0, 0, false, false);
        }

        public Candidate {
            Objects.requireNonNull(action, "action");
            features = Objects.requireNonNull(features, "features").clone();
        }
    }

    public record DecisionInput(
            int roundIndex,
            int selfHpPermyriad,
            boolean selfAlive,
            boolean selfCanDefend,
            List<Candidate> candidates,
            long decisionSeed,
            long squadFocusTargetId,
            Map<Long, Integer> plannedAttackersByTarget,
            Set<Long> plannedControlTargets,
            DirectorDirective activeDirective) {

        public DecisionInput(int roundIndex, int selfHpPermyriad, boolean selfAlive,
                             boolean selfCanDefend, List<Candidate> candidates) {
            this(roundIndex, selfHpPermyriad, selfAlive, selfCanDefend, candidates,
                    0L, 0L, Map.of(), Set.of(), null);
        }

        public DecisionInput {
            candidates = candidates == null ? List.of() : List.copyOf(candidates);
            plannedAttackersByTarget = plannedAttackersByTarget == null ? Map.of() : Map.copyOf(plannedAttackersByTarget);
            plannedControlTargets = plannedControlTargets == null ? Set.of() : Set.copyOf(plannedControlTargets);
        }
    }

    /** 用对战偏好样本训练副本怪物效用权重（确定性全批量逻辑回归，零随机数）。 */
    public static Profile trainProfile(List<PairwiseSample> samples, Profile baseProfile) {
        Profile base = baseProfile == null ? Profile.defaults() : baseProfile;
        TrainResult trained = MonsterUtilityAi.trainPairwiseLinearModel(FEATURE_COUNT, samples, TrainConfig.defaults());
        return base.withUtilityModel(trained.model());
    }

    /** 内置默认副本 Boss 配置：与 C++ 使用完全相同的 8 条标准副本战术样本（保持既有纯确定性基线）。 */
    public static Profile buildTrainedDefaultProfile() {
        List<PairwiseSample> samples = List.of(
                new PairwiseSample(new int[] {8000, 10000, 8000, 10000, 5000, 10000},
                        new int[] {1000, 0, 2000, 0, 0, 3000}, 1.0),
                new PairwiseSample(new int[] {7500, 10000, 6000, 10000, 5000, 10000},
                        new int[] {7500, 10000, 6000, 0, 5000, 10000}, 1.0),
                new PairwiseSample(new int[] {9000, 10000, 5000, 0, 0, 10000},
                        new int[] {1500, 10000, 5000, 0, 0, 10000}, 1.0),
                new PairwiseSample(new int[] {4000, 10000, 9000, 10000, 5000, 10000},
                        new int[] {4000, 0, 3000, 10000, 5000, 10000}, 1.0),
                new PairwiseSample(new int[] {5000, 10000, 7000, 0, 0, 10000},
                        new int[] {5000, 10000, 7000, 0, 0, 3000}, 1.0),
                new PairwiseSample(new int[] {6500, 10000, 7500, 10000, 10000, 10000},
                        new int[] {2000, 0, 4000, 0, 10000, 10000}, 1.0),
                new PairwiseSample(new int[] {3000, 10000, 8500, 10000, 5000, 10000},
                        new int[] {3000, 10000, 2000, 10000, 5000, 10000}, 1.0),
                new PairwiseSample(new int[] {8500, 0, 6000, 10000, 10000, 10000},
                        new int[] {1000, 10000, 2000, 0, 0, 3000}, 1.0)
        );
        return trainProfile(samples, Profile.defaults());
    }

    /** 按性格画像构造类玩家副本 AI 配置（与 C++ BuildArchetypeMonsterAiProfile 同权重）。 */
    public static Profile buildArchetypeProfile(Archetype archetype) {
        Archetype resolved = archetype == null ? Archetype.BALANCED : archetype;
        Profile base = buildTrainedDefaultProfile();
        int[] weights = base.utilityModel().weights().clone();
        for (int i = 0; i < FEATURE_COUNT; i++) {
            weights[i] += resolved.featureWeightBoosts[i];
        }
        LinearModel boosted = new LinearModel(weights, base.utilityModel().bias());
        return new Profile(
                resolved.enrageHpPermyriad,
                resolved.desperateHpPermyriad,
                resolved.emergencyDefendHpPermyriad,
                resolved.defendCooldownRounds,
                List.of(),
                boosted,
                resolved,
                resolved.humanImperfectionPermyriad,
                resolved.healerHateWeight,
                resolved.damageThreatWeight,
                resolved.defendCounterPenalty,
                resolved.focusStickinessBonus,
                resolved.squadAssistBonus,
                resolved.repeatSkillPenalty,
                resolved.lethalBonus);
    }

    /** 按怪物表 ID 与是否首领确定性分派性格画像（与 C++ SelectArchetypeForMonster 同映射）。 */
    public static Archetype selectArchetypeForMonster(int monsterTableId, boolean isBoss) {
        long unsignedId = Integer.toUnsignedLong(monsterTableId);
        if (isBoss) {
            Archetype[] bossPool = {Archetype.TACTICIAN, Archetype.ASSASSIN, Archetype.DISRUPTOR, Archetype.BERSERKER};
            return bossPool[(int) Long.remainderUnsigned(unsignedId, bossPool.length)];
        }
        Archetype[] minionPool = {
                Archetype.BALANCED, Archetype.ASSASSIN, Archetype.DISRUPTOR, Archetype.TACTICIAN, Archetype.BERSERKER
        };
        return minionPool[(int) Long.remainderUnsigned(unsignedId, minionPool.length)];
    }

    public static Profile buildDefaultHumanLikeProfile(int monsterTableId, boolean isBoss) {
        return buildArchetypeProfile(selectArchetypeForMonster(monsterTableId, isBoss));
    }

    private record DirectiveModifiers(
            int lowHpDelta,
            int healerDelta,
            int threatDelta,
            int uncontrolledDelta,
            int skillDelta,
            int defendBiasDelta,
            long preferredTargetId) {
        static final DirectiveModifiers ZERO = new DirectiveModifiers(0, 0, 0, 0, 0, 0, 0L);
    }

    private static DirectiveModifiers buildDirectiveModifiers(DirectorDirective d) {
        if (d == null) {
            return DirectiveModifiers.ZERO;
        }
        int stanceLowHp = 0;
        int stanceHealer = 0;
        int stanceThreat = 0;
        int stanceUncontrolled = 0;
        int stanceSkill = 0;
        int stanceDefend = 0;
        switch (d.stance()) {
            case HUNT_HEALER -> stanceHealer = 2500;
            case BURST_LOW_HP -> stanceLowHp = 2500;
            case DISRUPT_CARRY -> {
                stanceThreat = 2000;
                stanceUncontrolled = 2000;
            }
            case FORTIFY -> stanceDefend = 1500;
            case PRESSURE_ALL -> stanceSkill = 2000;
            case NONE -> { }
        }
        int cap = MAX_DIRECTOR_WEIGHT_DELTA + 2500;
        return new DirectiveModifiers(
                clamp(stanceLowHp + d.focusLowHpDelta(), -cap, cap),
                clamp(stanceHealer + d.focusHealerDelta(), -cap, cap),
                clamp(stanceThreat + d.focusThreatDelta(), -cap, cap),
                clamp(stanceUncontrolled, -cap, cap),
                clamp(stanceSkill + d.skillBiasDelta(), -cap, cap),
                clamp(stanceDefend + d.defendBiasDelta(), -cap, cap),
                d.preferredTargetId());
    }

    private record CandidateKey(long score, int formationSlot, long targetId, int actionId) {
    }

    private static boolean isBetterCandidate(CandidateKey lhs, CandidateKey rhs) {
        if (lhs.score != rhs.score) {
            return lhs.score > rhs.score;
        }
        int slotCmp = Integer.compareUnsigned(lhs.formationSlot, rhs.formationSlot);
        if (slotCmp != 0) {
            return slotCmp < 0;
        }
        int targetCmp = Long.compareUnsigned(lhs.targetId, rhs.targetId);
        if (targetCmp != 0) {
            return targetCmp < 0;
        }
        return Integer.compareUnsigned(lhs.actionId, rhs.actionId) < 0;
    }

    private static long evaluateCandidateScore(BtCtx ctx, Candidate cand, int phaseUrgency, DirectiveModifiers mods) {
        DecisionInput in = ctx.input;
        Profile prof = ctx.profile;
        int[] features = cand.features().clone();
        features[FEATURE_PHASE_URGENCY] = phaseUrgency;
        long score = prof.utilityModel().score(features);

        BattleAction act = cand.action();
        boolean isSkill = act.getActionType() == eBattleActionType.BATTLE_ACTION_SKILL;
        long targetId = act.getTargetId();
        int skillId = isSkill ? act.getSkillTableId() : 0;

        // 1. 慢脑姿态与权重补丁
        score += (long) mods.lowHpDelta * features[FEATURE_TARGET_MISSING_HP];
        score += (long) mods.uncontrolledDelta * features[FEATURE_TARGET_UNCONTROLLED];
        score += (long) mods.threatDelta * features[FEATURE_TARGET_THREAT];
        score += (long) mods.skillDelta * features[FEATURE_IS_SKILL];

        // 2. 短期记忆反套路：持续奶妈与近期高输出主核
        int effHealerWeight = prof.healerHateWeight() + mods.healerDelta;
        if (effHealerWeight != 0 && cand.targetHealerScore() > 0) {
            score += (long) effHealerWeight * cand.targetHealerScore();
        }
        int effDamageWeight = prof.damageThreatWeight() + mods.threatDelta;
        if (effDamageWeight != 0 && cand.targetDamageScore() > 0) {
            score += (long) effDamageWeight * cand.targetDamageScore();
        }

        // 3. 反制连续龟缩防御
        if (prof.defendCounterPenalty() > 0 && cand.targetDefendStreak() > 0 && !cand.likelyLethal()) {
            long streak = Math.min(cand.targetDefendStreak(), 3);
            long actionFactor = isSkill ? 5000L : 2500L;
            score -= (long) prof.defendCounterPenalty() * streak * actionFactor;
        }

        // 4. 集火目标黏性（最多连续维持 2 回合）
        if (prof.focusStickinessBonus() > 0 && targetId != 0L
                && targetId == ctx.lastFocusTargetId && ctx.focusStickyRounds < 2) {
            score += (long) prof.focusStickinessBonus() * MonsterUtilityAi.UTILITY_SCALE;
        }

        // 5. 小队协同黑板
        if (prof.squadAssistBonus() > 0 && targetId != 0L) {
            int alreadyPlanned = in.plannedAttackersByTarget().getOrDefault(targetId, 0);
            if (in.squadFocusTargetId() != 0L && targetId == in.squadFocusTargetId() && alreadyPlanned < 2) {
                score += (long) prof.squadAssistBonus() * MonsterUtilityAi.UTILITY_SCALE;
            } else if (alreadyPlanned >= 2 && !cand.likelyLethal()) {
                score -= (long) OVER_FOCUS_PENALTY_WEIGHT * MonsterUtilityAi.UTILITY_SCALE;
            }
        }
        if (cand.isControlSkill() && targetId != 0L && in.plannedControlTargets().contains(targetId)) {
            score -= (long) CONTROL_OVERLAP_PENALTY_WEIGHT * MonsterUtilityAi.UTILITY_SCALE;
        }

        // 6. 防技能机械复读
        if (prof.repeatSkillPenalty() > 0 && isSkill && skillId != 0
                && skillId == ctx.lastSkillId && ctx.repeatSkillStreak > 0 && !cand.likelyLethal()) {
            long streak = Math.min(ctx.repeatSkillStreak, 3);
            score -= (long) prof.repeatSkillPenalty() * streak * 5000L;
        }

        // 7. 极残血斩杀收割
        if (prof.lethalBonus() > 0 && cand.likelyLethal()) {
            score += (long) prof.lethalBonus() * MonsterUtilityAi.UTILITY_SCALE;
        }

        // 8. 慢脑显式点名集火建议
        if (mods.preferredTargetId != 0L && targetId == mods.preferredTargetId) {
            score += (long) PREFERRED_TARGET_BONUS_WEIGHT * MonsterUtilityAi.UTILITY_SCALE;
        }
        return score;
    }

    private static final class BtCtx {
        final DecisionInput input;
        final Profile profile;
        final BossPhaseId currentPhase;
        final long lastFocusTargetId;
        final int focusStickyRounds;
        final int lastSkillId;
        final int repeatSkillStreak;
        BattleAction selectedAction;

        BtCtx(DecisionInput input, Profile profile, BossPhaseId currentPhase,
              long lastFocusTargetId, int focusStickyRounds, int lastSkillId, int repeatSkillStreak) {
            this.input = input;
            this.profile = profile;
            this.currentPhase = currentPhase;
            this.lastFocusTargetId = lastFocusTargetId;
            this.focusStickyRounds = focusStickyRounds;
            this.lastSkillId = lastSkillId;
            this.repeatSkillStreak = repeatSkillStreak;
        }
    }

    /** 全进程共享的一份不可变副本怪物行为树定义。 */
    private static final TreeDef<BtCtx> SHARED_TREE = buildSharedTree();

    private static TreeDef<BtCtx> buildSharedTree() {
        BehaviorTree.Builder<BtCtx> b = new BehaviorTree.Builder<>();

        int desperateSurvival = b.sequence(
                b.condition((ctx, bb) -> {
                    DecisionInput in = ctx.input;
                    Profile prof = ctx.profile;
                    if (!in.selfCanDefend() || ctx.currentPhase != BossPhaseId.DESPERATE) {
                        return false;
                    }
                    DirectiveModifiers mods = buildDirectiveModifiers(in.activeDirective());
                    long adjustedThreshold = clampLong(
                            Integer.toUnsignedLong(prof.emergencyDefendHpPermyriad()) + (mods.defendBiasDelta / 2L),
                            0L, 5000L);
                    if (Integer.toUnsignedLong(in.selfHpPermyriad()) > adjustedThreshold) {
                        return false;
                    }
                    long readyRound = bb.getLongOr(BB_DEFEND_COOLDOWN_READY_ROUND, 0L);
                    return Long.compareUnsigned(Integer.toUnsignedLong(in.roundIndex()), readyRound) >= 0;
                }),
                b.action((ctx, bb) -> {
                    DirectiveModifiers mods = buildDirectiveModifiers(ctx.input.activeDirective());
                    int cooldown = ctx.profile.defendCooldownRounds();
                    if (mods.defendBiasDelta >= 1500 && cooldown > 1) {
                        cooldown--;
                    }
                    ctx.selectedAction = BattleAction.newBuilder()
                            .setActionType(eBattleActionType.BATTLE_ACTION_DEFEND)
                            .setTargetId(0)
                            .build();
                    long nextReady = Integer.toUnsignedLong(ctx.input.roundIndex())
                            + Integer.toUnsignedLong(cooldown);
                    bb.setLong(BB_DEFEND_COOLDOWN_READY_ROUND, nextReady);
                    return Status.SUCCESS;
                })
        );

        int utilityDecision = b.action((ctx, bb) -> {
            List<Candidate> cands = ctx.input.candidates();
            if (cands.isEmpty()) {
                return Status.FAILURE;
            }
            int phaseUrgency = switch (ctx.currentPhase) {
                case DESPERATE -> MonsterUtilityAi.UTILITY_SCALE;
                case ENRAGE -> MonsterUtilityAi.UTILITY_SCALE / 2;
                default -> 0;
            };
            DirectiveModifiers mods = buildDirectiveModifiers(ctx.input.activeDirective());

            int bestIdx = 0;
            CandidateKey bestKey = null;
            boolean hasSecond = false;
            int secondIdx = 0;
            CandidateKey secondKey = null;

            for (int i = 0; i < cands.size(); i++) {
                Candidate cand = cands.get(i);
                BattleAction act = cand.action();
                int actionId = act.getActionType() == eBattleActionType.BATTLE_ACTION_SKILL
                        ? act.getSkillTableId()
                        : act.getActionTypeValue();
                CandidateKey key = new CandidateKey(
                        evaluateCandidateScore(ctx, cand, phaseUrgency, mods),
                        cand.formationSlot(),
                        act.getTargetId(),
                        actionId);
                if (bestKey == null) {
                    bestIdx = i;
                    bestKey = key;
                } else if (isBetterCandidate(key, bestKey)) {
                    secondIdx = bestIdx;
                    secondKey = bestKey;
                    hasSecond = true;
                    bestIdx = i;
                    bestKey = key;
                } else if (!hasSecond || isBetterCandidate(key, secondKey)) {
                    secondIdx = i;
                    secondKey = key;
                    hasSecond = true;
                }
            }

            int chosenIdx = bestIdx;
            Profile prof = ctx.profile;
            if (hasSecond && prof.humanImperfectionPermyriad() > 0 && !cands.get(bestIdx).likelyLethal()
                    && bestKey.score > 0L && secondKey.score > 0L) {
                long gap = bestKey.score - secondKey.score;
                int margin = Math.min(prof.humanImperfectionPermyriad(), 3500);
                long allowedGap = (bestKey.score / MonsterUtilityAi.UTILITY_SCALE) * margin;
                if (gap >= 0L && gap <= allowedGap) {
                    long seed = ctx.input.decisionSeed()
                            ^ (Integer.toUnsignedLong(ctx.input.roundIndex()) << 32)
                            ^ HUMAN_IMPERFECTION_HASH_SALT;
                    long roll = Long.remainderUnsigned(splitMix64(seed), MonsterUtilityAi.UTILITY_SCALE);
                    if (roll < margin) {
                        chosenIdx = secondIdx;
                    }
                }
            }

            ctx.selectedAction = cands.get(chosenIdx).action();
            return Status.SUCCESS;
        });

        int root = b.reactiveSelector(desperateSurvival, utilityDecision);
        return b.build(root).orElseThrow();
    }

    private static final class PhaseCtx {
        int selfHpPermyriad = MonsterUtilityAi.UTILITY_SCALE;
        final int enrageHpPermyriad;
        final int desperateHpPermyriad;
        int combatEnterCount;
        int combatExitCount;

        PhaseCtx(int enrageHpPermyriad, int desperateHpPermyriad) {
            this.enrageHpPermyriad = enrageHpPermyriad;
            this.desperateHpPermyriad = desperateHpPermyriad;
        }
    }

    /** 单只副本怪的运行期 AI 控制器。 */
    public static final class Controller {
        private final Profile profile;
        private final PhaseCtx phaseCtx;
        private final Hfsm<PhaseCtx, Integer> phaseHfsm = new Hfsm<>();
        private final BehaviorTree.State btState = SHARED_TREE.createState();
        private long lastFocusTargetId;
        private int focusStickyRounds;
        private int lastSkillId;
        private int repeatSkillStreak;

        public Controller(Profile profile) {
            this.profile = Objects.requireNonNull(profile, "profile");
            this.phaseCtx = new PhaseCtx(profile.enrageHpPermyriad(), profile.desperateHpPermyriad());
            initPhaseHfsm();
        }

        private void initPhaseHfsm() {
            phaseHfsm.addState(BossPhaseId.ROOT.id(), StateConfig.<PhaseCtx, Integer>create()
                    .initialChild(BossPhaseId.COMBAT.id())
                    .onEvent((ev, ctx) -> ev == EVENT_DIE
                            ? EventOutcome.transitionTo(BossPhaseId.DEAD.id())
                            : EventOutcome.ignored()));

            phaseHfsm.addState(BossPhaseId.COMBAT.id(), StateConfig.<PhaseCtx, Integer>create()
                    .parent(BossPhaseId.ROOT.id())
                    .initialChild(BossPhaseId.OPENING.id())
                    .onEnter(ctx -> ctx.combatEnterCount++)
                    .onExit(ctx -> ctx.combatExitCount++));

            phaseHfsm.addState(BossPhaseId.OPENING.id(), StateConfig.<PhaseCtx, Integer>create()
                    .parent(BossPhaseId.COMBAT.id())
                    .onUpdate((ctx, dt) -> {
                        if (Integer.compareUnsigned(ctx.selfHpPermyriad, ctx.desperateHpPermyriad) <= 0) {
                            return BossPhaseId.DESPERATE.id();
                        }
                        if (Integer.compareUnsigned(ctx.selfHpPermyriad, ctx.enrageHpPermyriad) <= 0) {
                            return BossPhaseId.ENRAGE.id();
                        }
                        return Hfsm.INVALID_STATE;
                    }));

            phaseHfsm.addState(BossPhaseId.ENRAGE.id(), StateConfig.<PhaseCtx, Integer>create()
                    .parent(BossPhaseId.COMBAT.id())
                    .onUpdate((ctx, dt) -> Integer.compareUnsigned(ctx.selfHpPermyriad, ctx.desperateHpPermyriad) <= 0
                            ? BossPhaseId.DESPERATE.id()
                            : Hfsm.INVALID_STATE));

            phaseHfsm.addState(BossPhaseId.DESPERATE.id(), StateConfig.<PhaseCtx, Integer>create()
                    .parent(BossPhaseId.COMBAT.id()));

            phaseHfsm.addState(BossPhaseId.DEAD.id(), StateConfig.<PhaseCtx, Integer>create()
                    .parent(BossPhaseId.ROOT.id()));

            phaseHfsm.start(BossPhaseId.ROOT.id(), phaseCtx);
        }

        /** 推进本回合 HFSM 阶段并执行共享行为树，返回选定的合法行动。 */
        public Optional<BattleAction> decideAction(DecisionInput input) {
            if (input == null || !input.selfAlive()) {
                notifyDead();
                return Optional.empty();
            }
            phaseCtx.selfHpPermyriad = input.selfHpPermyriad();
            phaseHfsm.update(phaseCtx, 1);

            BtCtx btCtx = new BtCtx(input, profile, currentPhase(),
                    lastFocusTargetId, focusStickyRounds, lastSkillId, repeatSkillStreak);
            if (SHARED_TREE.tick(btCtx, btState) != Status.SUCCESS || btCtx.selectedAction == null) {
                return Optional.empty();
            }
            BattleAction chosen = btCtx.selectedAction;
            if (chosen.getTargetId() != 0L) {
                if (chosen.getTargetId() == lastFocusTargetId) {
                    focusStickyRounds++;
                } else {
                    lastFocusTargetId = chosen.getTargetId();
                    focusStickyRounds = 1;
                }
            }
            if (chosen.getActionType() == eBattleActionType.BATTLE_ACTION_SKILL && chosen.getSkillTableId() != 0) {
                if (chosen.getSkillTableId() == lastSkillId) {
                    repeatSkillStreak++;
                } else {
                    lastSkillId = chosen.getSkillTableId();
                    repeatSkillStreak = 1;
                }
            } else {
                lastSkillId = 0;
                repeatSkillStreak = 0;
            }
            return Optional.of(chosen);
        }

        /** 单位阵亡时触发 HFSM 死亡事件（冒泡至 ROOT → DEAD，退出 COMBAT 链）。 */
        public void notifyDead() {
            if (phaseHfsm.started() && currentPhase() != BossPhaseId.DEAD) {
                phaseHfsm.dispatch(EVENT_DIE, phaseCtx);
            }
        }

        public BossPhaseId currentPhase() {
            return BossPhaseId.fromId(phaseHfsm.currentLeaf());
        }

        public boolean isInCombat() {
            return phaseHfsm.isInState(BossPhaseId.COMBAT.id());
        }

        public int combatEnterCount() {
            return phaseCtx.combatEnterCount;
        }

        public int combatExitCount() {
            return phaseCtx.combatExitCount;
        }

        public Profile profile() {
            return profile;
        }

        public long lastFocusTargetId() {
            return lastFocusTargetId;
        }

        public int lastSkillId() {
            return lastSkillId;
        }
    }
}
