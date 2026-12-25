package com.game.guild;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.deadline.Deadline;
import com.game.guild.store.GuildH2;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

/** 积压读数：只数「欠着没做完」的行；读失败的那一项保留旧值，不能把正在响的告警压成 0。 */
class GuildBacklogGaugesTest {

    private static final long NOW = GuildH2.NOW;

    @Test
    void 从没读成功过的那一项停更时刻是零_别的不受影响() throws Exception {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        try (GuildH2 db = new GuildH2()) {
            GuildBacklogGauges gauges = new GuildBacklogGauges(db.backgroundTx(), meters);
            db.update("DROP TABLE guild_war_credit_owed");
            gauges.refresh(NOW, Deadline.after(10_000));
            assertThat(lastSuccess(meters, "guild.war_credit_owed_rows")).isZero();
            assertThat(lastSuccess(meters, "guild.trial_result_overdue")).isPositive();
            assertThat(lastSuccess(meters, "guild.trial_owed_rows")).isPositive();
            assertThat(lastSuccess(meters, "guild.asset_emblem_refund_owed_rows")).isPositive();
        }
    }

    @Test
    void 四项各数各的_一项读失败保留旧值_其余照常刷新() throws Exception {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        try (GuildH2 db = new GuildH2()) {
            GuildBacklogGauges gauges = new GuildBacklogGauges(db.backgroundTx(), meters);
            long overdue = NOW - GuildBacklogGauges.TRIAL_RESULT_OVERDUE_MS;
            String battle = "INSERT INTO guild_trial_battle(battle_id, work_shard, state, created_ms) VALUES (?, 3, ?, ?)";
            db.update(battle, 1L, 1, overdue - 1);
            db.update(battle, 2L, 1, overdue);
            db.update(battle, 3L, 2, overdue - 1);
            String reward = "INSERT INTO guild_activity_reward_owed(reward_id, work_shard, status) VALUES (?, 5, ?)";
            db.update(reward, 1L, 0);
            db.update(reward, 2L, 0);
            db.update(reward, 3L, 1);
            db.update("INSERT INTO guild_war_credit_owed(player_id, op_id) VALUES (1, 1), (1, 2), (2, 3)");
            db.update("INSERT INTO guild_emblem_refund_owed(player_id, purchase_op_id) VALUES (1, 1)");
            gauges.refresh(NOW, Deadline.after(10_000));
            assertThat(gauge(meters, "game.guild.trial.result.overdue")).as("刚好 7 分钟的不算").isEqualTo(1);
            assertThat(gauge(meters, "game.guild.trial.owed.rows")).isEqualTo(2);
            assertThat(gauge(meters, "game.guild.war.credit.owed.rows")).isEqualTo(3);
            assertThat(gauge(meters, "game.guild.asset.emblem.refund.owed.rows")).isEqualTo(1);

            db.update("DROP TABLE guild_war_credit_owed");
            db.update("DELETE FROM guild_emblem_refund_owed");
            gauges.refresh(NOW, Deadline.after(10_000));
            assertThat(gauge(meters, "game.guild.war.credit.owed.rows")).isEqualTo(3);
            assertThat(gauge(meters, "game.guild.asset.emblem.refund.owed.rows")).isZero();
        }
    }

    private static double lastSuccess(SimpleMeterRegistry meters, String reading) {
        return meters.get("game.gauge.refresh.last.success.epoch_seconds").tag("reading", reading).gauge().value();
    }

    private static double gauge(SimpleMeterRegistry meters, String name) {
        return meters.get(name).gauge().value();
    }
}
