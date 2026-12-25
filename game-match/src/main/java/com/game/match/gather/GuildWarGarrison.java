package com.game.match.gather;

import com.game.proto.BattlePlayerSnapshot;
import java.util.ArrayList;
import java.util.List;

/**
 * 帮战攻旗局的守旗阵（同 Go {@code guild_war_garrison.go}）。快照是成员登记时抓拍的养成，环境按开战这一刻，取进攻方的备战快照：
 * <ul>
 *   <li>赛季号与周词缀照抄进攻方：引擎只在全员周词缀一致时启用它，赛季限定技能也按赛季号筛；</li>
 *   <li>赛季印只在登记时的赛季就是本局赛季时保留；</li>
 *   <li>只对真人局有意义的字段清掉：路由（battle 会按它往登记人的 gate 推消息）、战斗道具、捕捉格、参战 buff，
 *       以及配表指纹（battle 逐份比对，旧指纹在配表更新之后会让整局被拒开）。</li>
 * </ul>
 * 没登记守旗阵时是空表：守方由副本模板出镇守使怪物。
 */
public final class GuildWarGarrison {

    private GuildWarGarrison() {
    }

    /** @throws IllegalArgumentException 有快照没有玩家号：写原件的一方出错，整局不开，不悄悄少一名守方 */
    public static List<BattlePlayerSnapshot> defenders(List<BattlePlayerSnapshot> registered, BattlePlayerSnapshot attacker) {
        List<BattlePlayerSnapshot> out = new ArrayList<>(registered.size());
        for (BattlePlayerSnapshot snapshot : registered) {
            if (snapshot.getPlayerId() == 0) {
                throw new IllegalArgumentException("guild war garrison snapshot has no player id");
            }
            BattlePlayerSnapshot.Builder guard = snapshot.toBuilder()
                    .setTeamIndex(1)
                    .setAiControlled(true)
                    .setActiveSeasonId(attacker.getActiveSeasonId())
                    .setSeasonWeeklyAffixId(attacker.getSeasonWeeklyAffixId())
                    .clearRouting()
                    .clearItems()
                    .clearPetCaptureSlots()
                    .clearBuffs()
                    .clearTableFingerprint();
            if (snapshot.getEquipmentEffects().hasSeasonSeal()
                    && snapshot.getEquipmentEffects().getSeasonSeal().getSeasonId() != attacker.getActiveSeasonId()) {
                guard.getEquipmentEffectsBuilder().clearSeasonSeal();
            }
            out.add(guard.build());
        }
        return out;
    }
}
