package com.game.guild.store;

import com.game.common.workshard.WorkShard;
import com.game.guild.store.pb.GuildApplicationRow;
import com.game.guild.store.pb.GuildAssetOpRow;
import com.game.guild.store.pb.GuildClientRequestRow;
import com.game.guild.store.pb.GuildDailyCounterRow;
import com.game.guild.store.pb.GuildEmblemRefundOwedRow;
import com.game.guild.store.pb.GuildMemberRow;
import com.game.guild.store.pb.GuildNameHoldRow;
import com.game.guild.store.pb.GuildPlayerOpSeqRow;
import com.game.guild.store.pb.GuildPlayerStateRow;
import com.game.guild.store.pb.GuildRow;
import com.game.pbmysql.PbMysql;
import com.game.pbmysql.TableOption;
import com.google.protobuf.Message;
import java.util.List;
import java.util.Set;

/**
 * 帮会核心表与资产各表的登记（guild-spec §1.2、§7.5、§7.11 第 2 步；guild-economy-spec §7.7 第 2 步）。表定义是 Java 自有的 {@code game/guild/guild_tables.proto}，
 * 不依赖同步来的 guild_db.proto；DDL 与已移植的 Go 基线逐字节相同（GuildTablesTest 对拍）。建表与启动核对见 {@code com.game.guild.GuildSchema}。
 */
public final class GuildTables {

    /** guild_player_op_seq（Q，锁序位置 5；guild-economy-spec §1.1）。 */
    public static final String PLAYER_OP_SEQ = "guild_player_op_seq";
    /** guild_asset_op（O，锁序位置 6）。 */
    public static final String ASSET_OP = "guild_asset_op";
    /** guild_daily_counter（C，锁序位置 7）。 */
    public static final String DAILY_COUNTER = "guild_daily_counter";
    /** guild_client_request（R，客户端幂等键的去重记录，排在 C 之后；2026-10-15）。 */
    public static final String CLIENT_REQUEST = "guild_client_request";
    /** guild_name_hold（H，帮会改名旧名保护表）。 */
    public static final String NAME_HOLD = "guild_name_hold";
    /** guild_emblem_refund_owed（E，帮徽买断的待退款行；排在活动、帮战各表之后，全序末尾）。 */
    public static final String EMBLEM_REFUND_OWED = "guild_emblem_refund_owed";

    /**
     * TiDB 上按 {@link #PARTITION_COLUMN} 分 64 区的表：每次捐献、兑换、领奖都写，前台语句都带玩家号，后台按同一列分工，分区号就是片号。
     * 不分区时它们的二级索引首列是状态或时间，全服写入都落在索引末尾那一个 Region。
     */
    public static final Set<String> PARTITIONED_BY_PLAYER = Set.of(ASSET_OP, DAILY_COUNTER, CLIENT_REQUEST);
    /** {@link #PARTITIONED_BY_PLAYER} 的分区列。 */
    public static final String PARTITION_COLUMN = "player_id";

    /**
     * 表名，顺序即全库表间锁序 G &lt; S &lt; M &lt; A &lt; Q &lt; O &lt; C &lt; R &lt; H &lt; E（tables.go:15-21；R 只由捐献 / 兑换预留在事务最后插入、
     * 由清理单行点删，H 在改名 / 建帮写完 guild 之后查改，E 由帮徽买断的终结插、转换删，见 guild_tables.proto）。4.6 往后追加 P。
     * 手写 SQL 里的表名字面量必须与这里（= guild_tables.proto 的 table_name）一致，GuildTablesTest 钉住。
     */
    public static final List<String> NAMES = List.of("guild", "guild_player_state", "guild_member", "guild_application",
            PLAYER_OP_SEQ, ASSET_OP, DAILY_COUNTER, CLIENT_REQUEST, NAME_HOLD, EMBLEM_REFUND_OWED);

    /** 与 {@link #NAMES} 一一对应的表消息原型。 */
    public static final List<Message> PROTOTYPES = List.of(GuildRow.getDefaultInstance(),
            GuildPlayerStateRow.getDefaultInstance(), GuildMemberRow.getDefaultInstance(),
            GuildApplicationRow.getDefaultInstance(), GuildPlayerOpSeqRow.getDefaultInstance(),
            GuildAssetOpRow.getDefaultInstance(), GuildDailyCounterRow.getDefaultInstance(),
            GuildClientRequestRow.getDefaultInstance(), GuildNameHoldRow.getDefaultInstance(),
            GuildEmblemRefundOwedRow.getDefaultInstance());

    private GuildTables() {
    }

    /** 登记了 {@link #NAMES} 全部表的 pbmysql 实例（不碰库）。 */
    public static PbMysql registry() {
        PbMysql db = new PbMysql();
        for (int i = 0; i < NAMES.size(); i++) {
            db.register(PROTOTYPES.get(i), PARTITIONED_BY_PLAYER.contains(NAMES.get(i))
                    ? new TableOption[] {TableOption.withTiDBHashPartitions(PARTITION_COLUMN, WorkShard.SHARDS)}
                    : new TableOption[0]);
        }
        return db;
    }
}
