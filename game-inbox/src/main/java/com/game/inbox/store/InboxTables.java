package com.game.inbox.store;

import com.game.common.inbox.InboxShards;
import com.game.common.player.PlayerRouteAuthority;
import com.game.pbmysql.PbMysql;
import com.game.pbmysql.SchemaMigration;
import com.game.pbmysql.TableOption;
import com.game.pbmysql.TidbLayout;
import com.game.proto.player_inbox.player_inbox_audit;
import com.game.proto.player_inbox.player_inbox_gift_ledger_row;
import com.game.proto.player_inbox.player_inbox_gift_refund_row;
import com.game.proto.player_inbox.player_inbox_item_row;
import com.game.proto.player_inbox.player_inbox_stream;
import java.util.List;
import javax.sql.DataSource;

/**
 * 收件箱五张表的唯一登记：表结构直接取同步来的契约 {@code proto/player_inbox/player_inbox_table.proto}（mmorpg 的唯一事实源，设计 §4.1；
 * PARITY 第 ③ 条的审计列 10–15 随它而来），经 game-pbmysql 建表（选项按扩展字段号读，mmorpg 的 {@code OptionTableName} 等同样生效）。
 * 部署命名空间库（{@code <ns>}）里与玩家表同库。
 *
 * <p>TiDB 上流、条目、审计三张按片号切成 16 段、不许合并（同 mmorpg {@code go/player_inbox/internal/inbox/presplit.go}）：每场战斗结算都写，
 * 主键与索引都以片号打头，行又从不成片删除。赠礼两张不切：退款表先插后删，台账只在付费赠礼到账时写。
 */
public final class InboxTables {

    private InboxTables() {
    }

    public static PbMysql registry() {
        PbMysql db = new PbMysql();
        TableOption presplit = TableOption.withTiDBPresplit(TidbLayout.shardCuts(InboxShards.SHARD_COUNT));
        db.register(player_inbox_stream.getDefaultInstance(), presplit);
        db.register(player_inbox_item_row.getDefaultInstance(), presplit);
        db.register(player_inbox_audit.getDefaultInstance(), presplit);
        db.register(player_inbox_gift_refund_row.getDefaultInstance());
        db.register(player_inbox_gift_ledger_row.getDefaultInstance());
        return db;
    }

    /**
     * 启动核对：只读、限时、不建表（见 {@link SchemaMigration}），连同它依赖的别家的表。不核对内容：收据永久保留，行数只增不减，
     * 整表核对迟早会超时。
     */
    public static PbMysql sync(DataSource dataSource, SchemaMigration.ReadOnlyCheck... more) {
        PbMysql db = registry();
        SchemaMigration.verify("game-inbox", dataSource, List.of(db), connection -> {
            PlayerRouteAuthority.verifySchema(connection);
            try (var required = connection.prepareStatement(
                    "SELECT admission_proto,source_instance,protocol_version,save_seq,status FROM player_final_save WHERE 1=0");
                 var ignored = required.executeQuery()) { }
            for (SchemaMigration.ReadOnlyCheck check : more) {
                check.run(connection);
            }
        });
        return db;
    }
}
