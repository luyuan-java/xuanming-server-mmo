package com.game.match.precheck;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.deadline.Deadline;
import com.game.match.MatchProperties;
import com.game.match.port.RedisPlayerStatusReader;
import com.game.match.testing.FakePlayerStatus;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.match.MatchMode;
import org.junit.jupiter.api.Test;

/** 离线托管放行规则、成局盖章、月卡投影解析与配置缺省测试（对齐 Go {@code playercontract} / {@code gather.go}）。 */
class OfflineHostedRulesTest {

    private static final long PLAYER = 1001L;

    @Test
    void allowed遵循首领禁_PVE组队放_单人禁_PVP看开关() {
        assertThat(OfflineHostedRules.allowed(MatchMode.MATCH_MODE_PVE_TEAM, 0, false)).isTrue();
        assertThat(OfflineHostedRules.allowed(MatchMode.MATCH_MODE_PVE_TEAM, 1, true)).isFalse();
        assertThat(OfflineHostedRules.allowed(MatchMode.MATCH_MODE_PVE_SOLO, 0, true)).isFalse();
        assertThat(OfflineHostedRules.allowed(MatchMode.MATCH_MODE_UNSPECIFIED, 0, true)).isFalse();
        assertThat(OfflineHostedRules.allowed(MatchMode.MATCH_MODE_1V1, 0, false)).isFalse();
        assertThat(OfflineHostedRules.allowed(MatchMode.MATCH_MODE_1V1, 0, true)).isTrue();
        assertThat(OfflineHostedRules.allowed(MatchMode.MATCH_MODE_GUILD_WAR_PVP, 0, false)).isFalse();
        assertThat(OfflineHostedRules.allowed(MatchMode.MATCH_MODE_GUILD_WAR_PVP, 0, true)).isTrue();
    }

    @Test
    void stamp不放行时请托管中的人出去_在线的照常且旧到期不作数_放行时盖月卡到期_读失败不拦开战() {
        BattlePlayerSnapshot hosted = BattlePlayerSnapshot.newBuilder()
                .setPlayerId(PLAYER).setOfflineHosted(true).setAfkHostingUntilMs(999L).build();
        FakePlayerStatus players = new FakePlayerStatus().afkPassExpiryMs(PLAYER, 1_800_000_000_000L);

        assertThat(OfflineHostedRules.stamp(hosted, MatchMode.MATCH_MODE_1V1_VALUE, 0, false,
                players, Deadline.after(1_000))).isEmpty();
        assertThat(OfflineHostedRules.stamp(hosted, MatchMode.MATCH_MODE_PVE_TEAM_VALUE, 2, true,
                players, Deadline.after(1_000))).isEmpty();

        BattlePlayerSnapshot online = OfflineHostedRules.stamp(hosted.toBuilder().setOfflineHosted(false).build(),
                MatchMode.MATCH_MODE_1V1_VALUE, 0, false, players, Deadline.after(1_000)).orElseThrow();
        assertThat(online.getAfkHostingUntilMs()).isZero();
        assertThat(players.reads).isEmpty();

        BattlePlayerSnapshot pveOk = OfflineHostedRules.stamp(hosted, MatchMode.MATCH_MODE_PVE_TEAM_VALUE, 0, false,
                players, Deadline.after(1_000)).orElseThrow();
        assertThat(pveOk.getOfflineHosted()).isTrue();
        assertThat(pveOk.getAfkHostingUntilMs()).isEqualTo(1_800_000_000_000L);

        players.failAfkPass(PLAYER);
        BattlePlayerSnapshot readFailed = OfflineHostedRules.stamp(hosted, MatchMode.MATCH_MODE_PVE_TEAM_VALUE, 0, false,
                players, Deadline.after(1_000)).orElseThrow();
        assertThat(readFailed.getOfflineHosted()).isTrue();
        assertThat(readFailed.getAfkHostingUntilMs()).isZero();
    }

    @Test
    void parseAfkPassExpiryMs与MatchProperties缺省开关() {
        assertThat(RedisPlayerStatusReader.parseAfkPassExpiryMs(null)).isZero();
        assertThat(RedisPlayerStatusReader.parseAfkPassExpiryMs("")).isZero();
        assertThat(RedisPlayerStatusReader.parseAfkPassExpiryMs("-5")).isZero();
        assertThat(RedisPlayerStatusReader.parseAfkPassExpiryMs("+5")).isZero();
        assertThat(RedisPlayerStatusReader.parseAfkPassExpiryMs("bad")).isZero();
        assertThat(RedisPlayerStatusReader.parseAfkPassExpiryMs(" 1800001000 ")).isEqualTo(1_800_001_000_000L);

        MatchProperties props = new MatchProperties(null, null, null, null, null, null, null, null, null, null, null, null);
        assertThat(props.offlineHostedPvp()).isFalse();
    }
}
