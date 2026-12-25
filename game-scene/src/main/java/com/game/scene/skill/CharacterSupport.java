package com.game.scene.skill;

import com.game.battle.engine.ClassSkillRules;
import com.game.battle.engine.SeasonRules;
import com.game.battle.engine.SupportEffectRules;
import com.game.localization.ServerTextIds;
import com.game.proto.SupportEffectBreakdown;
import com.game.proto.SupportEffectSource;
import com.game.proto.SupportEffectSummary;
import com.game.scene.player.PlayerLevels;
import com.game.scene.world.ScenePlayer;

/** 从同一场景线程上的穿戴投影和已学技能计算人物治疗与独立容量盾。 */
public final class CharacterSupport {
    private CharacterSupport() {}

    private static final class Selection {
        private double gain, loss;
        private int gainIndex = -1, lossIndex = -1;
        void consider(double value, int index) {
            if (Double.isFinite(value) && value > gain) { gain = value; gainIndex = index; }
            if (Double.isFinite(value) && value < loss) { loss = value; lossIndex = index; }
        }
        double total() { return gain + loss; }
        void project(SupportEffectBreakdown.Builder output) {
            for (int index : new int[] {gainIndex, lossIndex}) if (index >= 0) {
                var source = output.getSourcesBuilder(index);
                source.setEffectiveBonusBps(source.getRawBonusBps()).clearReason();
            }
        }
    }

    /** @param activeSeasonId 进行中的赛季号，没有为 0：赛季技能只列当季的，人人按免费重数生效 */
    public static SupportEffectSummary build(ScenePlayer player, int activeSeasonId) {
        var equipment = player.attributes().equipment().effects();
        var summary = SupportEffectRules.begin(equipment).setInBattle(player.inBattle());
        var catalog = player.skillCatalog();
        var owned = player.learnedSkills();
        int level = PlayerLevels.effective(player.level());
        boolean complete = equipment.getSupportSourcesComplete() && !player.inBattle();
        var healing = new Selection();
        var shield = new Selection();
        var mana = new Selection();
        double legacyHeal = 0;
        var equippedNonActive = SkillLoadoutRules.collectEquippedNonActiveSkills(catalog, player.classId(), level, owned);
        var rows = catalog.classRows(player.classId()).stream().filter(row -> ClassSkillCatalog.forSubject(row, 1)
                && SeasonRules.isSkillActiveInSeason(row.getSeasonId(), activeSeasonId)).toList();
        // 与战斗快照的 skill_ranks 同一份（C++ PlayerSkillSystem::FillBattleSnapshot）：生效且装配着的已学技能，加当季免费技能
        var ranks = new java.util.TreeMap<Integer, Integer>(Integer::compareUnsigned);
        for (var entry : owned.entries()) {
            int id = entry.getSkillId();
            var skill = catalog.row(id);
            if (skill == null) {
                if (entry.getRank() != 0 && !SupportEffectRules.retiredSkill(id)) complete = false;
                continue;
            }
            if (skill.getBattleModel() == 1 && skill.getAbilityKind() > 1 && !equippedNonActive.contains(id)) continue;
            int rank = catalog.effectiveRank(player.classId(), level, owned, id);
            if (rank != 0) ranks.put(id, rank);
        }
        for (var row : rows) {
            if (row.getSeasonId() == 0) continue;
            int rank = SeasonRules.effectiveSeasonalSkillRank(level, row.getUnlockLevel(), row.getMaxRank());
            if (rank != 0) ranks.put(row.getId(), rank);
        }
        for (var active : ranks.entrySet()) {
            int id = active.getKey();
            int rank = active.getValue();
            var skill = catalog.row(id);
            if (ClassSkillRules.parsePassiveStat(skill.getPassiveStat()) == ClassSkillRules.PassiveStat.OUTGOING_HEAL) {
                double value = skill.getPassivePercent() * ClassSkillRules.passiveRankFactor(rank);
                legacyHeal += value;
                summary.getHealingBuilder().addSources(SupportEffectSource.newBuilder().setKind(2).setEffectKind(1)
                        .setSkillTableId(id).setName(ServerTextIds.encodeTable("Skill", id, "name")).setRawBonusBps(value * 10000)
                        .setEffectiveBonusBps(value * 10000).setInfinite(true));
            }
            if (skill.getBattleModel() != 1 || skill.getAbilityKind() != 2) continue;
            for (int buffId : skill.getInitEffectList()) {
                var buff = catalog.buff(buffId);
                if (buff == null) { complete = false; continue; }
                if (buff.getBattleOp() != 6 || buff.getTriggerEvent() != 0) continue;
                int stat = buff.getModifierStat();
                if (stat == 9) { mana.consider(buff.getRatio(), -1); continue; }
                if (stat != 8 && stat != 17) continue;
                var part = stat == 17 ? summary.getShieldBuilder() : summary.getHealingBuilder();
                (stat == 17 ? shield : healing).consider(buff.getRatio(), part.getSourcesCount());
                part.addSources(SupportEffectSource.newBuilder().setKind(2).setEffectKind(stat == 17 ? 2 : 1)
                        .setName(ServerTextIds.encodeTable("Skill", id, "name")).setSkillTableId(id).setRawBonusBps(buff.getRatio() * 10000)
                        .setInfinite(buff.getInfiniteDuration() != 0)
                        .setReason(ServerTextIds.encode(ServerTextIds.SERVER_BATTLE_MODIFIER_STRONGER_OVERRIDE)));
            }
        }
        healing.project(summary.getHealingBuilder());
        shield.project(summary.getShieldBuilder());
        double healBonus = legacyHeal + healing.total() + equipment.getOutgoingHealBps() / 10000.0;
        double shieldBonus = shield.total() + equipment.getShieldCapacityBps() / 10000.0;
        for (var skill : rows) for (int id : skill.getEffectList()) if (catalog.buff(id) == null) complete = false;
        summary.getHealingBuilder().setTotalBonusBps(healBonus * 10000).setComplete(complete);
        summary.getShieldBuilder().setTotalBonusBps(shieldBonus * 10000).setComplete(complete);
        for (var skill : rows) {
            int rank = ranks.getOrDefault(skill.getId(), 0);
            int category = SupportEffectRules.manaCategory(skill, catalog::buff);
            double discount = equipment.getManaReductionBpsOrDefault(category, 0) - mana.total() * 10000;
            for (int id : skill.getEffectList()) {
                var buff = catalog.buff(id);
                if (buff == null) continue;
                var preview = SupportEffectRules.preview(skill, buff, level, rank, player.attributes().derived().maxMana(),
                        buff.getBattleOp() == 9 ? shieldBonus : healBonus, discount, complete);
                if (preview.isPresent()) { summary.addPreviews(preview.get()); break; }
            }
        }
        return summary.build();
    }
}
