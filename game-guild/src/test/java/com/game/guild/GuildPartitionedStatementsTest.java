package com.game.guild;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.pbmysql.testing.PartitionedStatements;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 按玩家分 64 区的三张表（{@code GuildTables#PARTITIONED_BY_PLAYER}）：碰它们的每一条语句要么带 {@code player_id} 等值 / IN（只读一个分区），
 * 要么登记在这里。红了 = 新加或改动的语句在 TiDB 上要把 64 个分区各读一遍：先想清楚能不能带上玩家号，不能才登记原因。
 */
class GuildPartitionedStatementsTest {

    private static final Map<String, String> MULTI_PARTITION = Map.of(
            "SELECT player_id FROM guild_asset_op WHERE op_id = ? LIMIT 2",
            "只带 op_id 的入口（人工终结、assetopfix 读行）先查这行属于哪个玩家：op_id 是主键前缀，每个分区各探一次",
            "FROM guild_asset_op WHERE status = ? AND created_ms < ? ORDER BY created_ms ASC, op_id ASC LIMIT ?",
            "assetopfix 列卡住的未决行，要看全部玩家",
            "FROM guild_asset_op WHERE status = ? ORDER BY next_attempt_ms ASC, op_id ASC LIMIT ?) AS head",
            "未决行按类的读数，要看全部分区；行数封顶",
            "o.updated_ms FROM guild_asset_op o",
            "回档检查按玩家列表查：player_id IN (…) 在 appliedOpsSql 拼的下一段里，TiDB 按列表里的玩家裁剪分区",
            "SELECT op_id FROM guild_asset_op WHERE guild_id = ? AND kind = ? AND ref_id = ? AND status = ? LIMIT 1",
            "同帮同徽记有没有在途的买断：下单的可能是帮里任何一名官员，走每个分区里 guild_id 打头的索引",
            "SELECT op_id, player_id FROM guild_asset_op WHERE guild_id = ? AND kind = ? AND status = ? AND deadline_ms > ?",
            "解散时提前截止本帮在途的买断：同上，一次解散只跑一遍");

    @Test
    void 分区表的语句只读一个分区_读多个的都登记了原因() throws Exception {
        assertThat(PartitionedStatements.violations(GuildSchema.registries(), MULTI_PARTITION, 30)).isEmpty();
    }
}
