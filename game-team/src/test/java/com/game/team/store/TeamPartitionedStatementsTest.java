package com.game.team.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.pbmysql.testing.PartitionedStatements;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 组队按 ID 分 64 区的表（为什么分见 {@link TeamTables}）：碰它们的每一条语句要么带分区列的等值 / IN（只读一个分区），要么登记在这里。
 * 红了 = 新加或改动的语句在 TiDB 上要把 64 个分区各读一遍：先想清楚能不能带上分区列，不能才登记原因。
 */
class TeamPartitionedStatementsTest {

    private static final Map<String, String> MULTI_PARTITION = Map.of(
            "WHERE 1=0", "启动时核对列名的空查询，不读任何行",
            "WHERE l.active=1 AND t.team_id IS NULL LIMIT 1", "启动核对：没办完的开战原件都还连着它的队伍；没办完的平时近空",
            "AND t.active_launch_id=l.request_id WHERE l.active=1",
            "接着办没办完的开战：先不知道是哪几份，每个分区只看 active=1 那一段的头两行",
            "SELECT request_id,actor_player_id FROM team_launch WHERE", "每分钟清一批办完满 30 天的原件，一批 100 行");

    @Test
    void 分区表的语句只读一个分区_读多个的都登记了原因() throws Exception {
        assertThat(PartitionedStatements.violations(List.of(TeamTables.registry()), MULTI_PARTITION, 25)).isEmpty();
    }
}
