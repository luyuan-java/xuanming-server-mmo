package com.game.guild;

import com.game.guild.activity.ActivityTables;
import com.game.guild.store.GuildTables;
import com.game.guild.war.GuildWarTables;
import com.game.pbmysql.PbMysql;
import com.game.pbmysql.SchemaMigration;
import java.util.List;
import javax.sql.DataSource;

/**
 * 帮会服务拥有的全部表：发布步骤 {@code --migrate} 与启动核对用同一份登记。不看活动、帮战、资产通道的开关：
 * 迁移只跑一次，之后谁打开开关都不必再补表。
 */
public final class GuildSchema {

    private GuildSchema() {
    }

    public static List<PbMysql> registries() {
        return List.of(GuildTables.registry(), ActivityTables.registry(), GuildWarTables.registry());
    }

    /** 启动核对：只读、限时、不建表（见 {@link SchemaMigration}）。 */
    public static void verify(DataSource dataSource) {
        SchemaMigration.verify("game-guild", dataSource, registries());
    }
}
