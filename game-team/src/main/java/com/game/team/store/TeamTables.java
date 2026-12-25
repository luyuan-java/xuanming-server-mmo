package com.game.team.store;

import com.game.common.workshard.WorkShard;
import com.game.pbmysql.PbMysql;
import com.game.pbmysql.SchemaMigration;
import com.game.pbmysql.TableOption;
import com.game.pbmysql.TidbLayout;
import com.game.team.proto.*;
import java.sql.SQLException;
import java.util.List;
import javax.sql.DataSource;

/**
 * Team唯一持久化契约。成员索引（epoch 只增）与解散墓碑永久保留；闲置满 24 小时的队伍由后台解散，请求回执与整队开战原件满 30 天删掉
 * （{@code TeamMaintenance}）。都由业务按条件清，不配置表级 TTL。
 *
 * <p>TiDB 上怎么铺开（同 mmorpg {@code go/match/internal/authority/table_placement.go}，MySQL 上不生效）：队伍、请求回执、整队开战原件三张每次操作都写、
 * 又有带时间列的索引，写入总落在末尾，分 64 区后每条索引有 64 个末尾；开战原件的主键是字符串，按 KEY 分。成员、邀请、申请、开战占用四张的主键与索引
 * 都以打散的永久号打头，切成 16 段、不许合并（占用表按 {@code request_id} 打头的那条是随机 UUID，本来就散）。
 */
public final class TeamTables {
    private TeamTables() {}
    public static PbMysql registry() {
        var db=new PbMysql();
        db.register(TeamPolicyRow.getDefaultInstance(),TableOption.withTableName("team_policy"),TableOption.withPrimaryKey("id"));
        db.register(TeamAuthorityRow.getDefaultInstance(),TableOption.withTableName("team_authority"),TableOption.withPrimaryKey("team_id"),TableOption.withIndexes("tombstone,idle_expires_ms,team_id"),
                TableOption.withTiDBHashPartitions("team_id",WorkShard.SHARDS));
        db.register(TeamMemberAuthorityRow.getDefaultInstance(),TableOption.withTableName("team_member_authority"),TableOption.withPrimaryKey("player_id"),TableOption.withIndexes("team_id,player_id"),
                TableOption.withTiDBPresplit(TidbLayout.scatteredIdCuts()));
        db.register(TeamInviteAuthorityRow.getDefaultInstance(),TableOption.withTableName("team_invite_authority"),TableOption.withPrimaryKey("invitee_id","team_id"),TableOption.withIndexes("team_id,invitee_id","invitee_id,expires_ms,team_id","initiator_player_id,expires_ms,team_id"),
                TableOption.withTiDBPresplit(TidbLayout.scatteredIdCuts()));
        db.register(TeamApplicationAuthorityRow.getDefaultInstance(),TableOption.withTableName("team_application_authority"),TableOption.withPrimaryKey("player_id","team_id"),TableOption.withIndexes("team_id,player_id","player_id,expires_ms,team_id","recipient_player_id,expires_ms,team_id"),
                TableOption.withTiDBPresplit(TidbLayout.scatteredIdCuts()));
        db.register(TeamLaunchRoleRow.getDefaultInstance(),TableOption.withTableName("team_launch_role"),TableOption.withPrimaryKey("player_id","request_id"),TableOption.withIndexes("request_id,player_id","player_id,state,request_id"),
                TableOption.withTiDBPresplit(TidbLayout.scatteredIdCuts()));
        db.register(TeamActionRow.getDefaultInstance(),TableOption.withTableName("team_action"),TableOption.withPrimaryKey("player_id","request_id"),TableOption.withIndexes("created_ms,player_id,request_id"),
                TableOption.withTiDBHashPartitions("player_id",WorkShard.SHARDS));
        db.register(TeamLaunchRow.getDefaultInstance(),TableOption.withTableName("team_launch"),TableOption.withPrimaryKey("request_id"),TableOption.withIndexes("state,updated_ms,request_id","active,updated_ms,request_id"),
                TableOption.withTiDBKeyPartitions("request_id",WorkShard.SHARDS));
        return db;
    }
    /** 启动核对：只读、限时、不建表（见 {@link SchemaMigration}）。 */
    public static void sync(DataSource source,SchemaMigration.ReadOnlyCheck...more){
        SchemaMigration.verify("game-team",source,List.of(registry()),more);
    }
    public static byte[] policy(boolean allowCrossZone){return com.game.common.team.TeamPolicyAuthority.canonicalContract(allowCrossZone);}
    public static byte[] policy(boolean allowCrossZone,int pvpRatingGapMax){return com.game.common.team.TeamPolicyAuthority.canonicalContract(allowCrossZone,pvpRatingGapMax);}
    public static void ensurePolicy(DataSource source,boolean allowCrossZone)throws SQLException{
        ensurePolicy(source,allowCrossZone,com.game.common.team.TeamPolicyContract.DEFAULT_PVP_RATING_GAP_MAX);
    }
    public static void ensurePolicy(DataSource source,boolean allowCrossZone,int pvpRatingGapMax)throws SQLException{
        try(var connection=source.getConnection()){
            connection.setAutoCommit(false);
            try{
                com.game.common.team.TeamPolicyAuthority.ensure(connection,allowCrossZone,pvpRatingGapMax,3);
                connection.commit();
            }catch(SQLException|RuntimeException failure){try{connection.rollback();}catch(SQLException rollback){failure.addSuppressed(rollback);}throw failure;}
        }
    }
}
