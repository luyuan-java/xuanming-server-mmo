package com.game.battle.engine;

import com.game.localization.ServerTextIds;
import com.game.proto.EquipmentArtifactSource;
import com.game.proto.EquipmentEffects;
import com.game.proto.SupportEffectSource;
import com.game.proto.SupportEffectSummary;
import com.game.proto.SupportSkillPreview;
import com.game.table.BuffTable;
import com.game.table.SkillTable;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.stream.Collectors;

/** 场景中立预览与战斗结算共用的施放方规则。 */
public final class SupportEffectRules {
    private static final Set<Integer> RETIRED = loadRetiredSkills();

    private SupportEffectRules() {}

    private static Set<Integer> loadRetiredSkills() {
        try (var stream = SupportEffectRules.class.getResourceAsStream("/contract/retired_skill_ids.txt")) {
            if (stream == null) throw new IllegalStateException("missing retired skill contract");
            return Arrays.stream(new String(stream.readAllBytes(), StandardCharsets.US_ASCII).trim().split(","))
                    .map(String::trim).map(Integer::parseUnsignedInt).collect(Collectors.toUnmodifiableSet());
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public static boolean retiredSkill(int id) { return RETIRED.contains(id); }

    public static double baseValue(double flat, double perLevel, int level, double basis, double ratio, int rank) {
        double value = Math.max(0, flat + perLevel * Integer.toUnsignedLong(level) + basis * ratio)
                * ClassSkillRules.supportRankFactor(rank);
        return Double.isFinite(value) ? value : 0;
    }

    public static double applyBonus(double base, double bonus) { return base * Math.max(0, 1 + bonus); }

    public static long discountMana(long original, double reductionBps) {
        long bps = Double.isFinite(reductionBps) ? (long) Math.clamp(reductionBps, 0, 3000) : 0;
        return original - Long.divideUnsigned(original, 10000) * bps - Long.remainderUnsigned(original, 10000) * bps / 10000;
    }

    public static int manaCategory(SkillTable skill, IntFunction<BuffTable> lookup) {
        if (skill.getBattleModel() != 1) return 0;
        for (int id : skill.getEffectList()) {
            var row = lookup.apply(id);
            if (row != null && row.getBattleOp() == 1) return skill.getDamageType() == 1 ? 1 : 2;
        }
        boolean restoreMana = false;
        for (int id : skill.getEffectList()) {
            var row = lookup.apply(id);
            if (row == null) continue;
            switch (row.getBattleOp()) {
                case 2, 8 -> { return 3; }
                case 9 -> { return 4; }
                case 13 -> { if (row.getStateKind() >= 1 && row.getStateKind() <= 7) return row.getStateKind() + 4; }
                case 7 -> { if (row.getStateKind() == 7) return 11; }
                case 14, 15 -> { return 11; }
                case 3 -> restoreMana = true;
                default -> { }
            }
        }
        return restoreMana ? 0 : 12;
    }

    public static SupportEffectSummary.Builder begin(EquipmentEffects equipment) {
        var summary = SupportEffectSummary.newBuilder();
        for (int kind = 1; kind <= 2; kind++) {
            var part = kind == 1 ? summary.getHealingBuilder() : summary.getShieldBuilder();
            int capBps = 3200;
            boolean hasExplicitCap = false;
            part.setEquipmentCapBps(capBps).setComplete(equipment.getSupportSourcesComplete())
                    .setTotalBonusBps(kind == 1 ? equipment.getOutgoingHealBps() : equipment.getShieldCapacityBps());
            for (var source : equipment.getSupportSourcesList()) {
                if (source.getEffectKind() != kind) continue;
                part.addSources(source);
                if (source.getSourceCapBps() > 0) {
                    int boundedCap = Math.min(source.getSourceCapBps(), BattleEquipment.MAX_EFFECTIVE_SUPPORT_BPS);
                    capBps = hasExplicitCap ? Math.min(capBps, boundedCap) : boundedCap;
                    hasExplicitCap = true;
                }
            }
            part.setEquipmentCapBps(capBps);
            for (var artifact : equipment.getArtifactsList()) {
                if (artifact.getEffectId() != kind + 3) continue;
                part.addSources(SupportEffectSource.newBuilder().setKind(4).setItemId(artifact.getItemId())
                        .setEffectKind(kind).setConditional(true).setRawBonusBps(artifact.getBonusBps())
                        .setName(ServerTextIds.encodeTable("EquipArtifact", artifact.getEffectId(), "name"))
                        .setReason(artifactCondition(artifact, kind == 2)));
            }
        }
        return summary;
    }

    /** 治疗 / 护盾法宝的触发条件说明，下发文案令牌由客户端按语种渲染：次数上限没配的不提。 */
    private static String artifactCondition(EquipmentArtifactSource artifact, boolean shield) {
        String perRound = Integer.toUnsignedString(artifact.getPerRoundLimit());
        String perBattle = Integer.toUnsignedString(artifact.getBattleLimit());
        boolean hasPerRound = artifact.getPerRoundLimit() != 0, hasPerBattle = artifact.getBattleLimit() != 0;
        if (shield) {
            return hasPerRound && hasPerBattle ? ServerTextIds.encode(ServerTextIds.SERVER_SUPPORT_ARTIFACT_SHIELD_BOTH_FMT, perRound, perBattle)
                    : hasPerRound ? ServerTextIds.encode(ServerTextIds.SERVER_SUPPORT_ARTIFACT_SHIELD_ROUND_FMT, perRound)
                    : hasPerBattle ? ServerTextIds.encode(ServerTextIds.SERVER_SUPPORT_ARTIFACT_SHIELD_BATTLE_FMT, perBattle)
                    : ServerTextIds.encode(ServerTextIds.SERVER_SUPPORT_ARTIFACT_SHIELD_BASE);
        }
        String threshold = BigDecimal.valueOf(Integer.toUnsignedLong(artifact.getHealthThresholdBps()), 2).stripTrailingZeros().toPlainString();
        return hasPerRound && hasPerBattle ? ServerTextIds.encode(ServerTextIds.SERVER_SUPPORT_ARTIFACT_HEAL_BOTH_FMT, threshold, perRound, perBattle)
                : hasPerRound ? ServerTextIds.encode(ServerTextIds.SERVER_SUPPORT_ARTIFACT_HEAL_ROUND_FMT, threshold, perRound)
                : hasPerBattle ? ServerTextIds.encode(ServerTextIds.SERVER_SUPPORT_ARTIFACT_HEAL_BATTLE_FMT, threshold, perBattle)
                : ServerTextIds.encode(ServerTextIds.SERVER_SUPPORT_ARTIFACT_HEAL_BASE_FMT, threshold);
    }

    public static Optional<SupportSkillPreview> preview(SkillTable skill, BuffTable effect, int level, int rank,
            long maxMana, double bonus, double manaReductionBps, boolean complete) {
        int kind = switch (effect.getBattleOp()) {
            case 2 -> 1;
            case 8 -> 3;
            case 9 -> effect.getHitLimit() == 0 ? 2 : 0;
            default -> 0;
        };
        if (skill.getBattleModel() != 1 || kind == 0 || effect.getValueBasis() != 0) return Optional.empty();
        int referenceRank = rank == 0 ? 1 : rank;
        double base = baseValue(effect.getFlatValue(), effect.getPerLevel(), level, 0, effect.getRatio(), referenceRank);
        long mana = ClassSkillRules.manaCost(maxMana, skill.getManaPercent());
        return Optional.of(SupportSkillPreview.newBuilder().setSkillTableId(skill.getId()).setEffectKind(kind)
                .setReferenceRank(referenceRank).setLearned(rank != 0).setComplete(complete)
                .setBaseValue(base).setOutgoingBonusBps(bonus * 10000).setReferenceValue(whole(applyBonus(base, bonus)))
                .setOriginalManaCost(mana).setManaCost(discountMana(mana, manaReductionBps))
                .build());
    }

    private static long whole(double value) {
        if (!(value > 0) || !Double.isFinite(value)) return 0;
        if (value >= 0x1p64) return -1L;
        return value < 0x1p63 ? (long) value : Long.MIN_VALUE + (long) (value - 0x1p63);
    }
}
