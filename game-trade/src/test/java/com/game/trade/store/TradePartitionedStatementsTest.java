package com.game.trade.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.pbmysql.testing.PartitionedStatements;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@code trade_asset_op} 按玩家分 64 区：碰它的每一条语句要么带 {@code player_id} 等值（只读一个分区），要么登记在这里。
 * 红了 = 新加或改动的语句在 TiDB 上要把 64 个分区各读一遍：先想清楚能不能带上玩家号，不能才登记原因。
 */
class TradePartitionedStatementsTest {

    private static final Map<String, String> MULTI_PARTITION = Map.of(
            "FROM trade_asset_op WHERE ref_kind=2 AND ref_id=? ORDER BY op_id",
            "一张合同的指令散在双方玩家名下：走每个分区里 ref_id 打头的索引查出主键，之后逐行按完整主键锁、改",
            "FROM trade_asset_op WHERE op_id=? LIMIT 2",
            "运维只拿着指令号时先查它属于哪个玩家：op_id 是主键前缀，每个分区各探一次",
            "FROM trade_asset_op WHERE status=1 AND created_ms<? ORDER BY created_ms,op_id LIMIT ?",
            "运维列卡住的未决指令，要看全部玩家",
            "FROM trade_asset_op WHERE status=1 ORDER BY next_attempt_ms,op_id LIMIT ?) head",
            "最老未决指令的指标，要看全部分区；行数封顶");

    @Test
    void 分区表的语句只读一个分区_读多个的都登记了原因() throws Exception {
        assertThat(PartitionedStatements.violations(List.of(TradeTables.registry()), MULTI_PARTITION, 15)).isEmpty();
    }
}
