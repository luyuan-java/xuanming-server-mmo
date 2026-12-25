package com.game.scene.battle;

import com.game.proto.BaseAttributesComp;
import com.game.proto.BattleBuffEntry;
import com.game.proto.BattleItemEntry;
import com.game.proto.BattlePetSnapshot;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.BattleRouting;
import com.game.scene.player.BagItem;
import com.game.scene.player.BagType;
import com.game.scene.player.PlayerAttributes;
import com.game.scene.player.PlayerRealtimeBuffs;
import com.game.scene.world.ScenePlayer;
import com.game.table.BuffTable;
import com.game.table.ClassTable;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 玩家战斗快照的纯组装（基线 {@code BuildBattleSnapshot}，{@code pb.cpp:885-1103}；scene-battle-spec §1.3、§7.11 快照表）。逻辑线程上调用，不改状态。
 */
public final class BattleSnapshots {

    private static final Logger log = LoggerFactory.getLogger(BattleSnapshots.class);

    /** 派生速度为 0 时的兜底（基线 {@code pb.cpp:99-102}，2026-09-14 单位 ×12）。 */
    public static final long FALLBACK_SPEED = 120;
    private static final int BUFF_TYPE_STUN = 30;
    private static final int BUFF_TYPE_SILENCE = 31;
    private static final int BUFF_TYPE_FREEZE = 52;
    private static final long MILLIS_PER_BATTLE_ROUND = 6_000L;

    private BattleSnapshots() {
    }

    /**
     * 组快照。
     *
     * @param pets    出战宝宝的快照（{@code PetService.buildBattleSnapshot}，至多一只）
     * @param routing 路由（会话、gate 节点与实例、scene 节点与实例、zone）
     */
    public static BattlePlayerSnapshot build(ScenePlayer player, SceneBattleTables tables, List<BattlePetSnapshot> pets,
                                             BattleRouting routing) {
        return build(player, tables, pets, routing, 0, System.currentTimeMillis());
    }

    /**
     * 组快照（含当季免费赛季技能与开局冻结的 {@code active_season_id}）。
     */
    public static BattlePlayerSnapshot build(ScenePlayer player, SceneBattleTables tables, List<BattlePetSnapshot> pets,
                                             BattleRouting routing, int activeSeasonId) {
        return build(player, tables, pets, routing, activeSeasonId, System.currentTimeMillis());
    }

    /**
     * 组快照（含实时 Buff 按 {@code nowMs} 剩余时长换算回合的权威入口）。
     */
    public static BattlePlayerSnapshot build(ScenePlayer player, SceneBattleTables tables, List<BattlePetSnapshot> pets,
                                             BattleRouting routing, int activeSeasonId, long nowMs) {
        return build(player, tables, pets, routing, activeSeasonId, nowMs, 0L);
    }

    /**
     * 组快照（含实时 Buff 换算与扣除其他战斗预留后的净可用道具列表）。
     */
    public static BattlePlayerSnapshot build(ScenePlayer player, SceneBattleTables tables, List<BattlePetSnapshot> pets,
                                             BattleRouting routing, int activeSeasonId, long nowMs, long selfBattleId) {
        PlayerAttributes attributes = player.attributes();
        PlayerAttributes.Derived derived = attributes.derived();
        long health = attributes.health();
        long mana = attributes.mana();
        long speed = derived.speed();
        if (speed == 0) {
            log.warn("派生速度为 0，快照取兜底 {} player={}", FALLBACK_SPEED, Long.toUnsignedString(player.playerId()));
            speed = FALLBACK_SPEED;
        }
        BaseAttributesComp.Builder base = BaseAttributesComp.newBuilder().setHealth(health).setMana(mana).setSpeed(speed);
        ClassTable classRow = tables.classRow(player.classId());
        if (classRow != null) {
            // D8：成长属性不存档，取真实职业行的初值（现表 9 个职业初值相同，没有数值差异）；stamina 恒 0
            base.setArmor(classRow.getInitArmor())
                    .setStrength(classRow.getInitStrength())
                    .setCritchance(classRow.getInitCritchance())
                    .setResistance(classRow.getInitResistance());
        }
        BattlePlayerSnapshot.Builder snapshot = BattlePlayerSnapshot.newBuilder()
                .setPlayerId(player.playerId())
                .setPlayerName(player.name())
                .setAppearanceId(player.effectiveAppearanceId(java.time.Instant.now().getEpochSecond()))
                .setGender(player.gender())
                .setClassId(player.classId())
                .setLevel(com.game.scene.player.PlayerLevels.effective(player.level()))
                .setBaseAttributes(base)
                .setMaxHealth(derived.maxHealth() > 0 ? derived.maxHealth() : Math.max(health, 1))
                .setMaxMana(derived.maxMana() > 0 ? derived.maxMana() : Math.max(mana, 1))
                .setPhysicalAttack(derived.physicalAttack())
                .setMagicAttack(derived.magicAttack())
                .setDefense(derived.defense())
                .addAllPets(pets)
                .setRouting(routing)
                .setTeamIndex(0)
                .setTableFingerprint(tables.fingerprint())
                .setSpectateChatPrefValue(player.spectateChatPref());
        if (activeSeasonId != 0) {
            snapshot.setActiveSeasonId(activeSeasonId);
        }
        fillCosmetics(player, tables, snapshot);
        // 无装备战斗属性时保持旧快照的缺省 presence；消费者按 0 处理。
        if (!attributes.combat().equals(com.game.proto.CombatAttributes.getDefaultInstance())) {
            snapshot.setCombat(attributes.combat());
        }
        var equipment = attributes.equipment().effects();
        if (!equipment.equals(com.game.proto.EquipmentEffects.getDefaultInstance())) snapshot.setEquipmentEffects(equipment);
        var equippedNonActive = com.game.scene.skill.SkillLoadoutRules.collectEquippedNonActiveSkills(
                player.skillCatalog(), player.classId(), player.level(), player.learnedSkills());
        for (int skill : player.skills()) {
            var row = player.skillCatalog().row(skill);
            if (row != null && row.getSeasonId() != 0) {
                continue;
            }
            if (row != null && row.getBattleModel() == 1 && row.getAbilityKind() > 1
                    && !equippedNonActive.contains(skill)) {
                continue;
            }
            int rank = player.skillCatalog().effectiveRank(player.classId(), player.level(), player.learnedSkills(), skill);
            if (rank != 0) snapshot.putSkillRanks(skill, rank);
            // 原顺序；跳过 0 与查不到行的；剔除被动 / 持续施法 / 开关（引擎再过滤一次）
            if (skill != 0 && tables.skillExists(skill) && tables.castable(skill)) {
                snapshot.addSkillTableIds(skill);
            }
        }
        // 当季免费赛季技能按 skill_table_id 升序并入快照，开局随 active_season_id 冻结。
        if (activeSeasonId != 0) {
            int effLevel = com.game.scene.player.PlayerLevels.effective(player.level());
            for (var row : player.skillCatalog().classRows(player.classId())) {
                if (row.getSeasonId() != activeSeasonId
                        || !com.game.scene.skill.ClassSkillCatalog.forSubject(row, 1)) {
                    continue;
                }
                int effRank = com.game.battle.engine.SeasonRules.effectiveSeasonalSkillRank(
                        effLevel, row.getUnlockLevel(), row.getMaxRank());
                if (effRank <= 0) {
                    continue;
                }
                snapshot.putSkillRanks(row.getId(), effRank);
                if (tables.skillExists(row.getId()) && tables.castable(row.getId())) {
                    snapshot.addSkillTableIds(row.getId());
                }
            }
        }
        // 只取主背包；跳过数量 0 的堆；只取 battle_usable；按 config_id 无符号升序合并并扣除别的局已预留数量（PARITY 2026-11-10）
        Map<Integer, Long> items = new TreeMap<>(Integer::compareUnsigned);
        for (BagItem item : player.bags().bag(BagType.INVENTORY).items()) {
            if (item.size() == 0 || !tables.battleUsable(item.configId())) {
                continue;
            }
            items.merge(item.configId(), item.size(), Long::sum);
        }
        items.forEach((config, count) -> {
            long otherReserved = player.battleReservations().reservedByOtherBattles(selfBattleId, config);
            long net = Math.max(0L, count - otherReserved);
            if (net > 0L) {
                snapshot.addItems(BattleItemEntry.newBuilder().setItemTableId(config).setCount(net));
            }
        });
        // 携带场景实时持续 Buff：剔除控制类、瞬时与已到期条目；有限时长按剩余毫秒换算回合 max(1, ceil(ms / 6000))
        for (PlayerRealtimeBuffs.ActiveBuff buff : player.realtimeBuffs().activeBuffs()) {
            BuffTable row = tables.buff(buff.buffTableId());
            if (row == null) {
                continue;
            }
            int type = row.getBuffType();
            if (type == BUFF_TYPE_STUN || type == BUFF_TYPE_SILENCE || type == BUFF_TYPE_FREEZE) {
                continue;
            }
            boolean permanent = row.getInfiniteDuration() != 0;
            if (!permanent && PlayerRealtimeBuffs.finiteDurationMs(row) <= 0L) {
                continue;
            }
            int remainRounds;
            if (permanent) {
                remainRounds = 0;
            } else if (buff.expireAtMs() != 0L) {
                if (PlayerRealtimeBuffs.isExpired(buff.expireAtMs(), nowMs)) {
                    continue;
                }
                long remainingMs = buff.expireAtMs() - nowMs;
                long rounds = (remainingMs + MILLIS_PER_BATTLE_ROUND - 1L) / MILLIS_PER_BATTLE_ROUND;
                remainRounds = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, rounds));
            } else {
                remainRounds = 0;
            }
            long casterId = (buff.casterId() != 0L && buff.casterId() == player.entity()) ? player.playerId() : 0L;
            snapshot.addBuffs(BattleBuffEntry.newBuilder()
                    .setBuffId(buff.buffId())
                    .setBuffTableId(buff.buffTableId())
                    .setLayer(buff.layer())
                    .setRemainRounds(remainRounds)
                    .setCasterId(casterId));
        }
        return snapshot.build();
    }

    /** 战斗里可见的外观（零数值）：技能特效、脚底阵纹、入场与胜利横幅。只带已拥有且未下架的，真实快照与竞技快照共用（C++ {@code FillBattleSkillVfx}）。 */
    static void fillCosmetics(ScenePlayer player, SceneBattleTables tables, BattlePlayerSnapshot.Builder snapshot) {
        player.appearance().equippedSkillVfxView().forEach((skillId, cosmeticId) -> {
            if (skillId == 0 || cosmeticId <= 0) {
                return;
            }
            var vfx = tables.skillVfxCosmetic(cosmeticId);
            if (vfx != null && vfx.getSkillTableId() == skillId
                    && player.appearance().isSkillVfxOwned(cosmeticId - 1)) {
                snapshot.putEquippedSkillVfx(skillId, cosmeticId);
            }
        });
        int formSkinId = player.appearance().equippedShowcaseCosmetic(1);
        if (formSkinId > 0) {
            var sc = tables.showcaseCosmetic(formSkinId);
            if (sc != null && sc.getSlotKind() == 1 && player.appearance().isShowcaseCosmeticOwned(formSkinId - 1)) {
                snapshot.setFormationSkinId(formSkinId);
            }
        }
        int entranceSkinId = player.appearance().equippedShowcaseCosmetic(2);
        if (entranceSkinId > 0) {
            var sc = tables.showcaseCosmetic(entranceSkinId);
            if (sc != null && sc.getSlotKind() == 2 && player.appearance().isShowcaseCosmeticOwned(entranceSkinId - 1)) {
                snapshot.setEntranceVictorySkinId(entranceSkinId);
            }
        }
    }
}
