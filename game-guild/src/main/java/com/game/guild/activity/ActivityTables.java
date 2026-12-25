package com.game.guild.activity;

import com.game.guild.activity.pb.ActivityPoisonRow;
import com.game.guild.activity.pb.ActivityProgressRow;
import com.game.guild.activity.pb.ActivityRewardRow;
import com.game.guild.activity.pb.ActivitySlotRow;
import com.game.guild.activity.pb.TrialBattleRow;
import com.game.guild.activity.pb.TrialLaunchRoleRow;
import com.game.guild.activity.pb.TrialLaunchRow;
import com.game.guild.activity.pb.TrialLobbyRow;
import com.game.pbmysql.PbMysql;
import com.google.protobuf.Message;
import java.util.List;

/** 帮会活动与历练八张表的登记；定义在 {@code game/guild/activity_tables.proto}，改列先改那里。 */
public final class ActivityTables {

    private static final List<Message> PROTOTYPES = List.of(ActivityProgressRow.getDefaultInstance(),
            ActivitySlotRow.getDefaultInstance(), TrialLobbyRow.getDefaultInstance(), TrialBattleRow.getDefaultInstance(),
            ActivityRewardRow.getDefaultInstance(), ActivityPoisonRow.getDefaultInstance(),
            TrialLaunchRow.getDefaultInstance(), TrialLaunchRoleRow.getDefaultInstance());

    private ActivityTables() {
    }

    public static PbMysql registry() {
        PbMysql db = new PbMysql();
        PROTOTYPES.forEach(db::register);
        return db;
    }
}
