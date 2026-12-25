package com.game.match.gather;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.proto.BattleItemEntry;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.BattleRouting;
import com.game.proto.EquipmentEffects;
import com.game.proto.SeasonSealEffect;
import java.util.List;
import org.junit.jupiter.api.Test;

class GuildWarGarrisonTest {

    private static final BattlePlayerSnapshot ATTACKER = BattlePlayerSnapshot.newBuilder()
            .setPlayerId(1).setActiveSeasonId(7).setSeasonWeeklyAffixId(3).setTableFingerprint("now").build();

    private static BattlePlayerSnapshot registered(int sealSeason) {
        return BattlePlayerSnapshot.newBuilder()
                .setPlayerId(9).setPlayerName("guard").setMaxHealth(500)
                .setActiveSeasonId(6).setSeasonWeeklyAffixId(1).setTableFingerprint("old")
                .setPetCaptureSlots(2)
                .addItems(BattleItemEntry.getDefaultInstance())
                .setRouting(BattleRouting.getDefaultInstance())
                .setEquipmentEffects(EquipmentEffects.newBuilder()
                        .setSeasonSeal(SeasonSealEffect.newBuilder().setSeasonId(sealSeason).setSealId(101)))
                .build();
    }

    @Test
    void 养成照登记时的环境照开战这一刻的() {
        var guard = GuildWarGarrison.defenders(List.of(registered(6)), ATTACKER).getFirst();

        assertThat(guard.getMaxHealth()).isEqualTo(500);
        assertThat(guard.getTeamIndex()).isEqualTo(1);
        assertThat(guard.getAiControlled()).isTrue();
        assertThat(guard.getActiveSeasonId()).isEqualTo(7);
        assertThat(guard.getSeasonWeeklyAffixId()).isEqualTo(3);
        assertThat(guard.getEquipmentEffects().hasSeasonSeal()).as("上一季的赛季印不带进这一季").isFalse();
        assertThat(guard.hasRouting()).isFalse();
        assertThat(guard.getItemsCount()).isZero();
        assertThat(guard.getPetCaptureSlots()).isZero();
        assertThat(guard.getTableFingerprint()).as("旧指纹会让整局被拒开").isEmpty();
    }

    @Test
    void 本季登记的赛季印留着_没有玩家号的快照整局不开() {
        assertThat(GuildWarGarrison.defenders(List.of(registered(7)), ATTACKER).getFirst()
                .getEquipmentEffects().getSeasonSeal().getSealId()).isEqualTo(101);
        assertThat(GuildWarGarrison.defenders(List.of(), ATTACKER)).isEmpty();
        assertThatThrownBy(() -> GuildWarGarrison.defenders(List.of(BattlePlayerSnapshot.getDefaultInstance()), ATTACKER))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
