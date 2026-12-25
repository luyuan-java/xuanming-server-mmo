package com.game.data.store;

import com.game.data.snapshot.PlayerSnapshotRow;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;

/**
 * {@code player_snapshot} 的读写。读路径（data-ops-spec §3.3）一律走 {@code idx_snapshot_player (player_id, time_ms)}
 * 或主键；不分来源（scene 经 Kafka 的与 game-data 直写的同表同格式）。
 */
@Mapper
public interface PlayerSnapshotMapper {

    String U32 = "typeHandler=com.game.data.store.UnsignedIntTypeHandler";
    String U64 = "typeHandler=com.game.data.store.UnsignedLongTypeHandler";

    /** 元数据列（不取玩法数据本体，只给字节数）。 */
    String META = "snapshot_id, player_id, time_ms, cause, zone_id, owner_epoch, level, scene_config_id, pos_x, pos_y, pos_z, "
            + "OCTET_LENGTH(player_state) AS state_bytes, ingested_at, operator, note";

    /**
     * 多行插入（Kafka 落库路径）；主键已存在的行不动（重放幂等，同 {@link TransactionLogMapper#insertAll}）。
     * operator / note 取列缺省值空串。
     *
     * @return 受影响行数（连接串带 useAffectedRows=true 时 = 新插入的行数）
     */
    @Insert("""
            <script>
            INSERT INTO player_snapshot (snapshot_id, player_id, time_ms, cause, zone_id, owner_epoch, level,
                scene_config_id, pos_x, pos_y, pos_z, player_state, ingested_at, shard)
            VALUES
            <foreach collection="rows" item="r" separator=",">
                (#{r.snapshotId,""" + U64 + """
            }, #{r.playerId,""" + U64 + """
            }, #{r.timeMs}, #{r.cause}, #{r.zoneId,""" + U32 + """
            }, #{r.ownerEpoch,""" + U64 + """
            }, #{r.level,""" + U32 + """
            },
                 #{r.sceneConfigId,""" + U32 + """
            }, #{r.posX}, #{r.posY}, #{r.posZ}, #{r.playerState}, #{ingestedAt}, #{r.shard})
            </foreach>
            ON DUPLICATE KEY UPDATE snapshot_id = snapshot_id
            </script>""")
    int insertAll(@Param("rows") List<PlayerSnapshotRow> rows, @Param("ingestedAt") long ingestedAt);

    /**
     * game-data 直写一份快照（手工 / 维护前 / 安全快照）：号是刚从全服租约池发的，用普通 INSERT——撞主键说明号源出了问题，
     * 必须报错回滚，不能像 Kafka 落库那样按幂等吞掉。
     *
     * @return 受影响行数（恰好 1）
     */
    @Insert("""
            INSERT INTO player_snapshot (snapshot_id, player_id, time_ms, cause, zone_id, owner_epoch, level,
                scene_config_id, pos_x, pos_y, pos_z, player_state, ingested_at, operator, note, shard)
            VALUES (#{r.snapshotId,""" + U64 + """
            }, #{r.playerId,""" + U64 + """
            }, #{r.timeMs}, #{r.cause}, #{r.zoneId,""" + U32 + """
            }, #{r.ownerEpoch,""" + U64 + """
            }, #{r.level,""" + U32 + """
            },
                #{r.sceneConfigId,""" + U32 + """
            }, #{r.posX}, #{r.posY}, #{r.posZ}, #{r.playerState}, #{ingestedAt}, #{operator}, #{note}, #{r.shard})""")
    int insertDirect(@Param("r") PlayerSnapshotRow row, @Param("ingestedAt") long ingestedAt,
                     @Param("operator") String operator, @Param("note") String note);

    /** 按号取一份快照（含玩法数据本体）；没有为 null。 */
    @Results(id = "playerSnapshot", value = {
            @Result(column = "snapshot_id", property = "snapshotId", typeHandler = UnsignedLongTypeHandler.class),
            @Result(column = "player_id", property = "playerId", typeHandler = UnsignedLongTypeHandler.class),
            @Result(column = "zone_id", property = "zoneId", typeHandler = UnsignedIntTypeHandler.class),
            @Result(column = "owner_epoch", property = "ownerEpoch", typeHandler = UnsignedLongTypeHandler.class),
            @Result(column = "level", property = "level", typeHandler = UnsignedIntTypeHandler.class),
            @Result(column = "scene_config_id", property = "sceneConfigId", typeHandler = UnsignedIntTypeHandler.class)})
    @Select("SELECT " + META + ", player_state FROM player_snapshot WHERE snapshot_id = #{id," + U64 + "}")
    PlayerSnapshotEntry findById(@Param("id") long snapshotId);

    /**
     * 某玩家在 {@code atMs}（含）之前、原因在白名单里的最近一份快照的元数据；同毫秒并列取号大的（只为结果确定，号的大小不代表先后）。没有为 null。
     * 白名单由调用方给（按时刻选源的缺省白名单不含安全快照，见 SnapshotCauses.POINT_IN_TIME_SOURCES）。
     */
    @ResultMap("playerSnapshot")
    @Select("""
            <script>
            SELECT""" + " " + META + " " + """
              FROM player_snapshot
             WHERE player_id = #{player,""" + U64 + """
            } AND time_ms &lt;= #{atMs} AND cause IN
             <foreach collection="causes" item="c" open="(" separator="," close=")">#{c}</foreach>
             ORDER BY time_ms DESC, snapshot_id DESC LIMIT 1
            </script>""")
    PlayerSnapshotEntry findLatestAtOrBefore(@Param("player") long player, @Param("atMs") long atMs,
                                             @Param("causes") Collection<Integer> causes);

    /**
     * 某玩家的快照元数据（半开窗口 [since, until)），可按原因过滤（空 = 全部），正序或倒序（时间、快照号），至多 {@code limit} 条。
     */
    @ResultMap("playerSnapshot")
    @Select("""
            <script>
            SELECT""" + " " + META + " " + """
              FROM player_snapshot
             WHERE player_id = #{player,""" + U64 + """
            } AND time_ms &gt;= #{since} AND time_ms &lt; #{until}
             <if test="causes != null and !causes.isEmpty()">
               AND cause IN <foreach collection="causes" item="c" open="(" separator="," close=")">#{c}</foreach>
             </if>
             <choose>
               <when test="desc">ORDER BY time_ms DESC, snapshot_id DESC</when>
               <otherwise>ORDER BY time_ms, snapshot_id</otherwise>
             </choose>
             LIMIT #{limit}
            </script>""")
    List<PlayerSnapshotEntry> listByPlayer(@Param("player") long player, @Param("since") long since,
                                           @Param("until") long until, @Param("causes") Collection<Integer> causes,
                                           @Param("desc") boolean desc, @Param("limit") int limit);

    /**
     * 保留期清理：删一个桶里「内容时刻与拍摄时刻都早于 {@code before}」、原因在 {@code causes} 里的一批快照（多副本分桶互斥清理）。
     * 多判一个 {@code ingested_at}：game-data 直写的快照内容时刻可能远早于拍摄时刻（玩家很久没上线），只看 time_ms 会把刚拍的删掉；
     * 而拍摄时刻总不早于内容时刻，所以 time_ms 上的范围条件照样能走 {@code idx_snapshot_time(shard, time_ms)} 缩小扫描。
     */
    @Delete("""
            <script>
            DELETE FROM player_snapshot
             WHERE shard = #{shard} AND time_ms &lt; #{before} AND ingested_at &lt; #{before} AND cause IN
             <foreach collection="causes" item="c" open="(" separator="," close=")">#{c}</foreach>
             LIMIT #{limit}
            </script>""")
    int deleteOlderThanInShard(@Param("shard") int shard, @Param("before") long before,
                               @Param("causes") Collection<Integer> causes, @Param("limit") int limit);

    /** 一个桶里还留着的最老一条过期快照的内容时刻（条件与上面的删除相同）；没有为 null。 */
    @Select("""
            <script>
            SELECT time_ms FROM player_snapshot
             WHERE shard = #{shard} AND time_ms &lt; #{before} AND ingested_at &lt; #{before} AND cause IN
             <foreach collection="causes" item="c" open="(" separator="," close=")">#{c}</foreach>
             ORDER BY time_ms LIMIT 1
            </script>""")
    Long oldestExpiredInShard(@Param("shard") int shard, @Param("before") long before,
                              @Param("causes") Collection<Integer> causes);
}
