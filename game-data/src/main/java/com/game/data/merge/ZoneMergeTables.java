package com.game.data.merge;

import com.game.data.merge.pb.ZoneMergeHistoryRow;
import com.game.pbmysql.PbMysql;

/** 合服历史表的登记；映射表 {@code zone_merged_into} 属于路由闸门那组表，不在这里。 */
public final class ZoneMergeTables {
    private ZoneMergeTables() {
    }

    public static PbMysql registry() {
        var db = new PbMysql();
        db.register(ZoneMergeHistoryRow.getDefaultInstance());
        return db;
    }
}
