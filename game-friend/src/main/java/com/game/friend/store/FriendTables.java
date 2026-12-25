package com.game.friend.store;

import com.game.friend.store.pb.FriendBlockRow;
import com.game.friend.store.pb.FriendCapacityRow;
import com.game.friend.store.pb.FriendEdgeRow;
import com.game.friend.store.pb.FriendRequestRow;
import com.game.pbmysql.PbMysql;

/** 好友服务拥有的四张表（结构见 game/friend/friend_tables.proto）：发布步骤 {@code --migrate} 与启动核对用同一份登记。 */
public final class FriendTables {

    private FriendTables() {
    }

    public static PbMysql registry() {
        PbMysql db = new PbMysql();
        db.register(FriendEdgeRow.getDefaultInstance());
        db.register(FriendRequestRow.getDefaultInstance());
        db.register(FriendCapacityRow.getDefaultInstance());
        db.register(FriendBlockRow.getDefaultInstance());
        return db;
    }
}
