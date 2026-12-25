package com.game.match;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.pbmysql.testing.PartitionedStatements;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 匹配按 ID 分 64 区的表（为什么分见 {@link MatchTables}）：碰它们的每一条语句要么带分区列的等值 / IN（只读一个分区），要么登记在这里。
 * 红了 = 新加或改动的语句在 TiDB 上要把 64 个分区各读一遍：先想清楚能不能带上分区列，不能才登记原因。后台按片分工的扫描走
 * {@code PbMysql#findAllInShards}，不在此列。
 */
class MatchPartitionedStatementsTest {

    private static final Map<String, String> MULTI_PARTITION = Map.ofEntries(
            Map.entry("WHERE 1=0", "启动时核对列名的空查询，不读任何行"),

            // 撮合：同一张队列里的人分散在全部分区，每条索引各取头几行按序归并，行数封顶
            Map.entry("SELECT mode,config_id,team_size FROM match_global_ticket WHERE state=1 LIMIT", "此刻有人排队的队列有哪些，最多看一万张票"),
            Map.entry("FROM match_global_ticket WHERE state=1 AND mode=? AND config_id=? AND team_size=? AND queue_unit_id=''",
                    "撮合段的一页单排票：按入队先后，页大小可配（缺省 512）"),
            Map.entry("FROM match_global_queue_unit WHERE state=1 AND mode=? AND config_id=? AND target_size=?", "撮合段的一页排队单位，同上"),
            Map.entry("FROM match_global_queue_unit WHERE state=1 AND mode=? AND enqueued_ms<? AND (enqueued_ms>? OR (enqueued_ms=? AND unit_id>?))",
                    "论剑换季：旧季还排着的单位都要关掉，只在停招之后跑，每页封顶"),

            // 到期与清理：要看全部对局，平时近空，行数封顶
            Map.entry("FROM match_global_formation f JOIN match_battle_completion t ON t.battle_id=f.battle_id WHERE f.state IN (2,3,4)",
                    "过了截止仍没有终局的成局：每副本都巡、互斥靠行锁，一页 16 局"),
            Map.entry("SELECT SUM(CASE WHEN f.retry_ms<=? AND f.deadline_ms<=? THEN", "上一条巡不动的局有多少（指标），每个状态封顶 1000 行"),
            Map.entry("SELECT battle_id AS k1,0 AS k2 FROM match_global_formation WHERE", "数据服务的只读巡检：到期未恢复的成局，取这一趟的上界"),
            Map.entry("SELECT battle_id FROM match_global_formation WHERE state IN (2,3,4) AND retry_ms<=? AND deadline_ms>0",
                    "滞留成局的列表：只在值班打开那一页时读，一页至多 100 局"),
            Map.entry("DELETE FROM match_rating_applied WHERE applied_at_ms < ? LIMIT ?", "按保留期分批清理入账标记"),

            // 观战大厅：公开对局按开局先后列，与谁在看无关
            Map.entry("FROM match_global_formation WHERE state=4 AND spectate_public=1 AND created_ms>=?", "可观战对局的列表、随机选场与计数"));

    @Test
    void 分区表的语句只读一个分区_读多个的都登记了原因() throws Exception {
        assertThat(PartitionedStatements.violations(MatchTables.registries(), MULTI_PARTITION, 60)).isEmpty();
    }
}
