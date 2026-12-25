package com.game.mail;
import com.game.common.workshard.WorkShard;
import com.game.mail.store.pb.*;
import com.game.pbmysql.PbMysql;
import com.game.pbmysql.SchemaMigration;
import com.game.pbmysql.TableOption;
import com.google.protobuf.Message;
import java.util.List;
import javax.sql.DataSource;
/** Java独立领域表的唯一登记，源为模块内proto。 */
public final class MailTables {
    /**
     * {@code mail_state} 与 {@code mail_asset_op} 在 TiDB 上按这一列分 64 区：每次读信、领取、删信都写这两张表，前台语句都带玩家号；
     * 附件投递与终态清理按同一列分工，分区号就是片号。
     */
    public static final String PARTITION_COLUMN = "player_id";

    public static PbMysql registry() {
        var db = new PbMysql();
        for (Message value : List.<Message>of(MailIdRow.getDefaultInstance(), MailRow.getDefaultInstance(),
                     MailRequestReceiptRow.getDefaultInstance(), MailCampaignRow.getDefaultInstance(),
                     MailCampaignShardRow.getDefaultInstance(), MailCampaignRecipientRow.getDefaultInstance(),
                     MailBoxRow.getDefaultInstance(), MailPlayerOpSeqRow.getDefaultInstance()))
            db.register(value);
        for (Message value : List.<Message>of(MailStateRow.getDefaultInstance(), MailAssetOpRow.getDefaultInstance()))
            db.register(value, TableOption.withTiDBHashPartitions(PARTITION_COLUMN, WorkShard.SHARDS));
        return db;
    }
    /** 启动核对：只读、限时、不建表（见 {@link SchemaMigration}）。 */
    public static PbMysql sync(DataSource dataSource, SchemaMigration.ReadOnlyCheck... more) {
        var db = registry();
        SchemaMigration.verify("game-mail", dataSource, List.of(db), more);
        return db;
    }
}
