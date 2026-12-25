package com.game.mail;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.pbmysql.testing.PartitionedStatements;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 按玩家分 64 区的两张表（{@code mail_state}、{@code mail_asset_op}）：碰它们的每一条语句要么带 {@code player_id} 等值（只读一个分区），
 * 要么登记在这里。红了 = 新加或改动的语句在 TiDB 上要把 64 个分区各读一遍：先想清楚能不能带上玩家号，不能才登记原因。
 */
class MailPartitionedStatementsTest {

    private static final Map<String, String> MULTI_PARTITION = Map.of(
            "SELECT m.mail_id,m.owner_player_id FROM mail_message m WHERE",
            "过期清理找候选：全服信的领取记录散在所有玩家名下，走两张表里 mail_id 打头的索引，每个分区各探一次；后台循环、限批",
            "WHERE o.mail_id=m.mail_id AND o.status NOT IN (2,3,5)) FOR UPDATE",
            "删广播邮件前在事务里再核一遍，理由同上；个人邮件走带玩家号的另一支",
            "DELETE FROM mail_state WHERE mail_id=? AND claim_state IN (0,1,3) LIMIT ?",
            "删广播邮件的领取记录，每个玩家名下都可能有一行",
            "FROM mail_asset_op WHERE status=1 ORDER BY next_attempt_ms,op_id LIMIT ?) head",
            "最老未决指令的指标，要看全部分区；行数封顶");

    @Test
    void 分区表的语句只读一个分区_读多个的都登记了原因() throws Exception {
        assertThat(PartitionedStatements.violations(List.of(MailTables.registry()), MULTI_PARTITION, 20)).isEmpty();
    }
}
