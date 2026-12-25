package com.game.rank;
import com.game.pbmysql.PbMysql;
import com.game.pbmysql.SchemaMigration;
import com.game.rank.store.pb.*;
import com.google.protobuf.Message;
import java.util.List;
import javax.sql.DataSource;
/** Java独立领域表的唯一登记，源为模块内proto。 */
public final class RankTables {
    public static PbMysql registry() {
        var db = new PbMysql();
        for (Message value : List.<Message>of(RankIdRow.getDefaultInstance(), RankBoardRow.getDefaultInstance(),
                     RankBoardShardRow.getDefaultInstance(),
                     RankScoreRow.getDefaultInstance(), RankInputReceiptRow.getDefaultInstance(), RankSettlementRow.getDefaultInstance(),
                     RankSnapshotRow.getDefaultInstance(), RankMailRewardRow.getDefaultInstance(), RankMutationRow.getDefaultInstance(),
                     RankRemovedEntryRow.getDefaultInstance()))
            db.register(value);
        return db;
    }
    /** 启动核对：只读、限时、不建表（见 {@link SchemaMigration}）。 */
    public static PbMysql sync(DataSource dataSource, SchemaMigration.ReadOnlyCheck... more) {
        var db = registry();
        SchemaMigration.verify("game-rank", dataSource, List.of(db), more);
        return db;
    }
}
