package com.game.guild;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.pbmysql.TableSchema;
import java.util.List;
import org.junit.jupiter.api.Test;

class GuildSchemaTest {

    /** 迁移与启动核对只看这份登记：漏掉一张，这张表就没人建、也没人核。三份登记之间不许重名（重名会被各自的列定义来回改）。 */
    @Test
    void 迁移登记齐全且不重名() {
        List<String> tables = GuildSchema.registries().stream()
                .flatMap(registry -> registry.tables().stream()).map(TableSchema::tableName).toList();
        assertThat(tables).doesNotHaveDuplicates().containsExactlyInAnyOrder(
                "guild", "guild_player_state", "guild_member", "guild_application", "guild_player_op_seq", "guild_asset_op",
                "guild_daily_counter", "guild_client_request", "guild_name_hold", "guild_emblem_refund_owed",
                "guild_activity_progress", "guild_activity_slot", "guild_activity_reward_owed", "guild_activity_result_poison",
                "guild_trial_lobby", "guild_trial_battle", "guild_trial_launch", "guild_trial_launch_role",
                "guild_war_leyline", "guild_war_garrison", "guild_war_weekly_progress", "guild_war_player_state",
                "guild_war_bounty", "guild_war_battle", "guild_war_rivalry", "guild_war_feud", "guild_war_credit_owed",
                "guild_jianghu_rival_summary", "guild_jianghu_grudge_record", "guild_jianghu_grudge_applied");
    }
}
