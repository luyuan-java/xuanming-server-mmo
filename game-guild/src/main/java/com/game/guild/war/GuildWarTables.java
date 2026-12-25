package com.game.guild.war;

import com.game.guild.war.pb.GuildJianghuGrudgeAppliedRow;
import com.game.guild.war.pb.GuildJianghuGrudgeRecordRow;
import com.game.guild.war.pb.GuildJianghuRivalSummaryRow;
import com.game.guild.war.pb.GuildWarBattleRow;
import com.game.guild.war.pb.GuildWarBountyRow;
import com.game.guild.war.pb.GuildWarCreditOwedRow;
import com.game.guild.war.pb.GuildWarFeudRow;
import com.game.guild.war.pb.GuildWarGarrisonRow;
import com.game.guild.war.pb.GuildWarLeylineRow;
import com.game.guild.war.pb.GuildWarPlayerStateRow;
import com.game.guild.war.pb.GuildWarRivalryRow;
import com.game.guild.war.pb.GuildWarWeeklyProgressRow;
import com.game.pbmysql.PbMysql;
import com.google.protobuf.Message;
import java.util.List;

/** 帮战九张表与帮派恩怨墙三张表的登记；定义在 {@code game/guild/war_tables.proto}，改列先改那里。 */
public final class GuildWarTables {

    private static final List<Message> PROTOTYPES = List.of(GuildWarLeylineRow.getDefaultInstance(),
            GuildWarGarrisonRow.getDefaultInstance(), GuildWarWeeklyProgressRow.getDefaultInstance(),
            GuildWarPlayerStateRow.getDefaultInstance(), GuildWarBountyRow.getDefaultInstance(),
            GuildWarBattleRow.getDefaultInstance(), GuildWarRivalryRow.getDefaultInstance(),
            GuildWarFeudRow.getDefaultInstance(), GuildWarCreditOwedRow.getDefaultInstance(),
            GuildJianghuRivalSummaryRow.getDefaultInstance(), GuildJianghuGrudgeRecordRow.getDefaultInstance(),
            GuildJianghuGrudgeAppliedRow.getDefaultInstance());

    private GuildWarTables() {
    }

    public static PbMysql registry() {
        PbMysql db = new PbMysql();
        PROTOTYPES.forEach(db::register);
        return db;
    }
}
