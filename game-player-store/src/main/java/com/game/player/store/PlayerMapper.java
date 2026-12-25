package com.game.player.store;

import com.game.player.store.audit.AuditOutboxEntry;
import com.game.player.store.audit.AuditOutboxRow;
import java.util.List;
import java.util.Optional;
import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 账号 / 玩家表的 SQL；运维入口仅复用同源最终存盘准入谓词，业务写入仍经 {@link PlayerStore}。 */
@Mapper
public interface PlayerMapper {

    // ASCII协议状态逐字节比较，避免部署collation放宽大小写或尾空格；不依赖数据库专有COLLATE。
    String EXACT_OPEN = "(OCTET_LENGTH(status)=4 AND ASCII(SUBSTRING(status,1,1))=79 AND ASCII(SUBSTRING(status,2,1))=80 AND ASCII(SUBSTRING(status,3,1))=69 AND ASCII(SUBSTRING(status,4,1))=78)";
    String EXACT_PENDING = "(OCTET_LENGTH(status)=7 AND ASCII(SUBSTRING(status,1,1))=80 AND ASCII(SUBSTRING(status,2,1))=69 AND ASCII(SUBSTRING(status,3,1))=78 AND ASCII(SUBSTRING(status,4,1))=68 AND ASCII(SUBSTRING(status,5,1))=73 AND ASCII(SUBSTRING(status,6,1))=78 AND ASCII(SUBSTRING(status,7,1))=71)";
    String EXACT_APPLIED = "(OCTET_LENGTH(status)=7 AND ASCII(SUBSTRING(status,1,1))=65 AND ASCII(SUBSTRING(status,2,1))=80 AND ASCII(SUBSTRING(status,3,1))=80 AND ASCII(SUBSTRING(status,4,1))=76 AND ASCII(SUBSTRING(status,5,1))=73 AND ASCII(SUBSTRING(status,6,1))=69 AND ASCII(SUBSTRING(status,7,1))=68)";
    // 全部写者/运维入口共用：未知、NULL、大小写或尾空格异常一律阻断，不读大快照。
    String BLOCKING_FINAL_STATUS = "(status IS NULL OR NOT (" + EXACT_OPEN + " OR " + EXACT_APPLIED + "))";


    // JDBC现有int API保留uint32位模式；SQL列始终存0..4294967295，回读先降为有符号int范围。
    String PLAYER_COLUMNS = "player_id,account,owner_revision,trade_listing_id,CASE WHEN zone_id>2147483647 THEN CAST(zone_id AS DECIMAL(20,0))-4294967296 ELSE zone_id END AS zone_id,name,name_key,class_id,gender,appearance_id,renamed_ms,afk_pass_expires_at,afk_pass_last_req_id,level,"
            + "CASE WHEN scene_config_id>2147483647 THEN CAST(scene_config_id AS DECIMAL(20,0))-4294967296 ELSE scene_config_id END AS scene_config_id,"
            + "pos_x,pos_y,pos_z,owner_epoch,owner_released,owner_lease_until,created_at,updated_at";

    @Insert("INSERT IGNORE INTO account (account, created_at) VALUES (#{account}, #{createdAt})")
    int insertAccountIfAbsent(@Param("account") String account, @Param("createdAt") long createdAt);

    /** 账号的口令记录（主键精确匹配，utf8mb4_bin）；账号不存在返回 null。 */
    @Select("SELECT account, password_hash FROM account WHERE account = #{account}")
    AccountPassword selectAccountPassword(@Param("account") String account);

    /**
     * 锁住账号行（主键上的记录锁，不带间隙锁），同一账号的建角在所有 login 实例之间串行。
     * 必须是事务里的<b>第一条</b>语句，见 {@link PlayerStore#createPlayerWithinCap}。账号不存在返回 null。
     */
    @Select("SELECT account FROM account WHERE account = #{account} FOR UPDATE")
    String lockAccount(@Param("account") String account);

    @Select("SELECT " + PLAYER_COLUMNS + " FROM player WHERE account = #{account} ORDER BY created_at, player_id")
    List<PlayerRow> selectByAccount(@Param("account") String account);

    @Select("SELECT COUNT(*) FROM player WHERE account = #{account}")
    int countByAccount(@Param("account") String account);

    /** 归属区在这几个区里的角色总数（走 idx_player_zone）；{@code zones} 是无符号值，不能为空。 */
    @Select("""
            <script>
            SELECT COUNT(*) FROM player WHERE zone_id IN
            <foreach collection="zones" item="zone" open="(" separator="," close=")">#{zone}</foreach>
            </script>
            """)
    long countByZones(@Param("zones") List<Long> zones);

    @Select("SELECT " + PLAYER_COLUMNS + " FROM player WHERE player_id = #{playerId}")
    PlayerRow selectById(@Param("playerId") long playerId);

    @Select("SELECT player_id FROM player WHERE name_key = #{nameKey}")
    Long selectPlayerIdByNameKey(@Param("nameKey") String nameKey);

    /** 带归属围栏原子修改角色名与改名时间戳；交易冻结或失去归属时影响 0 行。 */
    @Update("""
            UPDATE player
               SET name = #{newName}, name_key = #{newNameKey}, renamed_ms = #{now}, updated_at = #{now}
             WHERE player_id = #{playerId} AND owner_epoch = #{ownerEpoch} AND owner_released = 0 AND trade_listing_id = 0
            """)
    int updatePlayerName(@Param("playerId") long playerId, @Param("ownerEpoch") long ownerEpoch,
                         @Param("newName") String newName, @Param("newNameKey") String newNameKey,
                         @Param("now") long now);

    @Select("SELECT owner_player_id, held_until_ms FROM player_name_hold WHERE name_key = #{nameKey} FOR UPDATE")
    @ConstructorArgs({
            @Arg(column = "owner_player_id", javaType = long.class),
            @Arg(column = "held_until_ms", javaType = long.class)})
    PlayerStore.NameHoldRow selectNameHoldForUpdate(@Param("nameKey") String nameKey);

    @Delete("DELETE FROM player_name_hold WHERE name_key = #{nameKey}")
    int deleteNameHold(@Param("nameKey") String nameKey);

    @Insert("""
            INSERT INTO player_name_hold (name_key, owner_player_id, held_until_ms, updated_at)
            VALUES (#{nameKey}, #{ownerPlayerId}, #{heldUntilMs}, #{now})
            ON DUPLICATE KEY UPDATE owner_player_id = VALUES(owner_player_id),
                                    held_until_ms = VALUES(held_until_ms),
                                    updated_at = VALUES(updated_at)
            """)
    int upsertNameHold(@Param("nameKey") String nameKey, @Param("ownerPlayerId") long ownerPlayerId,
                       @Param("heldUntilMs") long heldUntilMs, @Param("now") long now);

    /** 调用者已持player主键锁；只读交易门禁，不复制账号或资产事实源。 */
    @Select("SELECT trade_listing_id FROM player WHERE player_id=#{playerId}")
    Long selectTradeListingId(@Param("playerId") long playerId);

    /** 旧准入E一旦封闭，即使撤单清锁也不能由迟到的PlayerEnter复活。 */
    @Select("SELECT COUNT(*) FROM player_trade_drain WHERE player_id=#{playerId} AND owner_epoch=#{epoch}")
    long countTradeSeals(@Param("playerId") long playerId, @Param("epoch") long epoch);

    /** {@code nameKey} 只由 {@link PlayerStore#nameKey} 计算，不从行对象取（行对象不携带唯一键，调用方无从填错）。 */
    @Insert("""
            INSERT INTO player (player_id, account, zone_id, name, name_key, class_id, gender, appearance_id, level,
                                scene_config_id, pos_x, pos_y, pos_z, owner_epoch, created_at, updated_at)
            VALUES (#{row.playerId}, #{row.account}, (CASE WHEN #{row.zoneId}<0 THEN #{row.zoneId}+4294967296 ELSE #{row.zoneId} END), #{row.name}, #{nameKey}, #{row.classId},
                    #{row.gender}, #{row.appearanceId}, #{row.level}, (CASE WHEN #{row.sceneConfigId}<0 THEN #{row.sceneConfigId}+4294967296 ELSE #{row.sceneConfigId} END),
                    #{row.posX}, #{row.posY}, #{row.posZ}, #{row.ownerEpoch}, #{row.createdAt}, #{row.updatedAt})
            """)
    int insertPlayer(@Param("row") PlayerRow row, @Param("nameKey") String nameKey);

    /** 建角专用的严格 INSERT；与目录行同事务，冲突必须回滚，不能 upsert 覆盖孤儿存档。 */
    @Insert("""
            INSERT INTO player_state (player_id, data, saved_epoch, updated_at)
            VALUES (#{playerId}, #{data}, 0, #{updatedAt})
            """)
    int insertInitialState(@Param("playerId") long playerId, @Param("data") byte[] data,
                           @Param("updatedAt") long updatedAt);

    /**
     * 夺权：只有上一个写者已释放（{@code owner_released = 1}）或它的租约已过期时才把 epoch 加一、标记为被持有并给新租约；
     * 否则影响 0 行。与随后的 {@link #selectOwnerEpoch} 必须在同一事务里（行锁保证读到的是本次自增的值）。
     */
    @Update("""
            UPDATE player
               SET owner_epoch = owner_epoch + 1, owner_released = 0, owner_lease_until = #{leaseUntil}, updated_at = #{now}
             WHERE player_id = #{playerId} AND trade_listing_id=0 AND (owner_released = 1 OR owner_lease_until < #{now})
            """)
    int claimOwnerEpoch(@Param("playerId") long playerId, @Param("now") long now, @Param("leaseUntil") long leaseUntil);

    @Select("SELECT owner_epoch FROM player WHERE player_id = #{playerId}")
    Long selectOwnerEpoch(@Param("playerId") long playerId);

    /** 带围栏的最终写回并释放归属：epoch 不是当前值（已被新的进场夺权）时影响 0 行。 */
    @Update("""
            UPDATE player
               SET level = #{level}, scene_config_id = (CASE WHEN #{sceneConfigId}<0 THEN #{sceneConfigId}+4294967296 ELSE #{sceneConfigId} END),
                   pos_x = #{posX}, pos_y = #{posY}, pos_z = #{posZ},
                   appearance_id = COALESCE(NULLIF(#{appearanceId}, ''), appearance_id),
                   afk_pass_expires_at = COALESCE(#{afkPassExpiresAt}, afk_pass_expires_at),
                   afk_pass_last_req_id = COALESCE(#{afkPassLastReqId}, afk_pass_last_req_id),
                   owner_released = 1, updated_at = #{updatedAt}
             WHERE player_id = #{playerId} AND owner_epoch = #{ownerEpoch} AND owner_released = 0
            """)
    int updateStateAndRelease(PlayerRow row);

    /**
     * 带围栏的在线存盘（不释放）：只有仍由这个 epoch 持有、且尚未释放时才写。
     * {@code owner_released = 0} 这一条让迟到的在线存盘永远盖不过已经提交的最终写回（最终写回会置 1）。
     */
    @Update("""
            UPDATE player
               SET level = #{level}, scene_config_id = (CASE WHEN #{sceneConfigId}<0 THEN #{sceneConfigId}+4294967296 ELSE #{sceneConfigId} END),
                   pos_x = #{posX}, pos_y = #{posY}, pos_z = #{posZ},
                   appearance_id = COALESCE(NULLIF(#{appearanceId}, ''), appearance_id),
                   afk_pass_expires_at = COALESCE(#{afkPassExpiresAt}, afk_pass_expires_at),
                   afk_pass_last_req_id = COALESCE(#{afkPassLastReqId}, afk_pass_last_req_id),
                   updated_at = #{updatedAt}
             WHERE player_id = #{playerId} AND owner_epoch = #{ownerEpoch} AND owner_released = 0
            """)
    int updateStateHeld(PlayerRow row);

    /**
     * 带围栏的交出（跨节点换图，归属协议第 6 步）：与 {@link #updateStateHeld} 同形地写回冻结快照，同时把 epoch 加一、
     * 把释放标记置为 {@code released}、给新租约 {@code leaseUntil}。只有仍由 {@code row.ownerEpoch} 持有、尚未释放、且剩余租约不短于安全边际
     * （{@code owner_lease_until >= requireLeaseAtLeast}）时才改，否则影响 0 行、什么也不改——判定条件（WHERE）不随 {@code released} 变。
     * 与随后的 {@link #selectOwnerEpoch} / {@link #selectOwnerForUpdate} 必须在同一事务里，见 {@link PlayerStore#handOffOwnership}。
     *
     * @param released 交出后 {@code owner_released} 的取值，只能是 0 或 1（由 {@link PlayerStore.HandOffMode} 决定，调用方不自己拼）：
     *                 0 = 新 epoch 保持未释放，等接手的节点来续约（跨节点换图，批次 5.2）；
     *                 1 = 新 epoch 同时释放，没有持有者，下一次夺权立即成功（跨 zone 传送，批次 5.4）。
     *                 为 1 时 {@code leaseUntil} 对夺权没有语义（夺权先看释放标记），只当这次尝试的标识
     */
    @Update("""
            UPDATE player
               SET level = #{row.level}, scene_config_id = (CASE WHEN #{row.sceneConfigId}<0 THEN #{row.sceneConfigId}+4294967296 ELSE #{row.sceneConfigId} END),
                   pos_x = #{row.posX}, pos_y = #{row.posY}, pos_z = #{row.posZ},
                   appearance_id = COALESCE(NULLIF(#{row.appearanceId}, ''), appearance_id),
                   afk_pass_expires_at = COALESCE(#{row.afkPassExpiresAt}, afk_pass_expires_at),
                   afk_pass_last_req_id = COALESCE(#{row.afkPassLastReqId}, afk_pass_last_req_id),
                   owner_epoch = owner_epoch + 1, owner_released = #{released}, owner_lease_until = #{leaseUntil},
                   updated_at = #{row.updatedAt}
             WHERE player_id = #{row.playerId} AND owner_epoch = #{row.ownerEpoch} AND owner_released = 0 AND trade_listing_id=0
               AND owner_lease_until >= #{requireLeaseAtLeast}
            """)
    int updateStateAndHandOff(@Param("row") PlayerRow row, @Param("leaseUntil") long leaseUntil,
                              @Param("requireLeaseAtLeast") long requireLeaseAtLeast, @Param("released") int released);

    /**
     * 加锁读归属三列（主键记录锁）：会等任何仍持有这一行行锁的在途事务结束，所以读到的结论确定——没提交的不会再提交。
     * 时限由调用方的事务超时给出（{@link PlayerStore#probeOwnership}）。玩家不存在返回 null。
     */
    @Select("SELECT owner_epoch, owner_released, owner_lease_until FROM player WHERE player_id = #{playerId} FOR UPDATE")
    @ConstructorArgs({
            @Arg(column = "owner_epoch", javaType = long.class),
            @Arg(column = "owner_released", javaType = boolean.class),
            @Arg(column = "owner_lease_until", javaType = long.class)})
    OwnerState selectOwnerForUpdate(@Param("playerId") long playerId);

    @Select("SELECT data FROM player_state WHERE player_id = #{playerId}")
    PlayerStateRow selectState(@Param("playerId") long playerId);

    /** 写玩家玩法数据（存在即覆盖）。必须在已通过围栏的同一事务里调用，见 {@link PlayerStore#saveState}。 */
    @Insert("""
            INSERT INTO player_state (player_id, data, saved_epoch, updated_at)
            VALUES (#{playerId}, #{data}, #{savedEpoch}, #{updatedAt})
            ON DUPLICATE KEY UPDATE data = VALUES(data), saved_epoch = VALUES(saved_epoch), updated_at = VALUES(updated_at)
            """)
    int upsertState(@Param("playerId") long playerId, @Param("data") byte[] data, @Param("savedEpoch") long savedEpoch,
                    @Param("updatedAt") long updatedAt);

    /** 带围栏的释放（不写状态）：只释放仍由这个 epoch 持有的归属，否则影响 0 行。 */
    @Update("""
            UPDATE player SET owner_released = 1, updated_at = #{now}
             WHERE player_id = #{playerId} AND owner_epoch = #{ownerEpoch} AND owner_released = 0
            """)
    int releaseOwner(@Param("playerId") long playerId, @Param("ownerEpoch") long ownerEpoch, @Param("now") long now);


    /** 先锁 player 才能调用；所有写方遵守 player → final-save 的唯一锁序。 */
    @Select("SELECT owner_epoch FROM player_final_save WHERE player_id=#{playerId} AND " + BLOCKING_FINAL_STATUS + " ORDER BY owner_epoch LIMIT 1 FOR UPDATE")
    Long selectBlockingFinalEpoch(@Param("playerId") long playerId);

    @Select("SELECT owner_epoch FROM player_final_save WHERE player_id=#{playerId} AND owner_epoch<>#{epoch} AND " + BLOCKING_FINAL_STATUS + " ORDER BY owner_epoch LIMIT 1 FOR UPDATE")
    Long selectOtherBlockingFinalEpoch(@Param("playerId") long playerId,@Param("epoch") long epoch);

    @Select("""
            SELECT player_id, owner_epoch, save_seq, protocol_version, source_instance, status,
                   level, scene_config_id, pos_x, pos_y, pos_z, appearance_id, afk_pass_expires_at, afk_pass_last_req_id,
                   data, payload_digest
              FROM player_final_save WHERE player_id = #{playerId} AND owner_epoch = #{epoch} FOR UPDATE
            """)
    @ConstructorArgs({
            @Arg(column="player_id", javaType=long.class), @Arg(column="owner_epoch", javaType=long.class),
            @Arg(column="save_seq", javaType=long.class), @Arg(column="protocol_version", javaType=int.class),
            @Arg(column="source_instance", javaType=String.class), @Arg(column="status", javaType=String.class),
            @Arg(column="level", javaType=Long.class), @Arg(column="scene_config_id", javaType=Long.class),
            @Arg(column="pos_x", javaType=Double.class), @Arg(column="pos_y", javaType=Double.class),
            @Arg(column="pos_z", javaType=Double.class), @Arg(column="appearance_id", javaType=String.class),
            @Arg(column="afk_pass_expires_at", javaType=Long.class), @Arg(column="afk_pass_last_req_id", javaType=Long.class),
            @Arg(column="data", javaType=byte[].class),
            @Arg(column="payload_digest", javaType=byte[].class)})
    PlayerStore.FinalSaveRow selectFinalSave(@Param("playerId") long playerId, @Param("epoch") long epoch);

    @Insert("""
            INSERT INTO player_final_save (player_id,owner_epoch,work_shard,save_seq,protocol_version,source_instance,status,
                    created_at,next_attempt_at) VALUES (#{playerId},#{epoch},#{shard},1,1,#{source},'OPEN',#{now},#{reviewAt})
            """)
    int insertFinalAdmission(@Param("playerId") long playerId,@Param("epoch") long epoch,@Param("shard") int shard,
                            @Param("source") String source,@Param("now") long now,@Param("reviewAt") long reviewAt);

    /** 只在已锁P且核原调用身份的新load中登记；旧空准入不允许UPDATE补权。 */
    @Insert("""
            INSERT INTO player_final_save (player_id,owner_epoch,work_shard,save_seq,protocol_version,source_instance,status,
                    admission_proto,created_at,next_attempt_at)
            VALUES (#{playerId},#{epoch},#{shard},1,1,#{source},'OPEN',#{admission},#{now},#{reviewAt})
            """)
    int insertFinalAdmissionOriginal(@Param("playerId") long playerId,@Param("epoch") long epoch,@Param("shard") int shard,
                                     @Param("source") String source,@Param("admission") byte[] admission,@Param("now") long now,
                                     @Param("reviewAt") long reviewAt);

    @Select("SELECT admission_proto FROM player_final_save WHERE player_id=#{playerId} AND owner_epoch=#{epoch} FOR UPDATE")
    // Optional明确这是单行BLOB，避免Mapper把byte[]当作多行byte结果集。
    Optional<byte[]> selectFinalAdmissionProto(@Param("playerId") long playerId,@Param("epoch") long epoch);

    @Insert("""
            INSERT INTO player_final_save (player_id,owner_epoch,work_shard,save_seq,protocol_version,source_instance,status,
                    level,scene_config_id,pos_x,pos_y,pos_z,appearance_id,afk_pass_expires_at,afk_pass_last_req_id,
                    data,payload_digest,created_at,next_attempt_at)
            VALUES (#{row.playerId},#{row.ownerEpoch},#{shard},1,1,#{source},'PENDING',#{row.level},(CASE WHEN #{row.sceneConfigId}<0 THEN #{row.sceneConfigId}+4294967296 ELSE #{row.sceneConfigId} END),
                    #{row.posX},#{row.posY},#{row.posZ},#{row.appearanceId},#{row.afkPassExpiresAt},#{row.afkPassLastReqId},
                    #{data},#{digest},#{now},#{now})
            """)
    int insertFinalSave(@Param("row") PlayerRow row,@Param("shard") int shard,@Param("data") byte[] data,@Param("digest") byte[] digest,
                        @Param("source") String source,@Param("now") long now);

    @Update("UPDATE player_final_save SET status='PENDING',level=#{row.level},scene_config_id=(CASE WHEN #{row.sceneConfigId}<0 THEN #{row.sceneConfigId}+4294967296 ELSE #{row.sceneConfigId} END),pos_x=#{row.posX},pos_y=#{row.posY},pos_z=#{row.posZ},appearance_id=#{row.appearanceId},afk_pass_expires_at=#{row.afkPassExpiresAt},afk_pass_last_req_id=#{row.afkPassLastReqId},data=#{data},payload_digest=#{digest},created_at=#{now},next_attempt_at=#{now} WHERE player_id=#{row.playerId} AND owner_epoch=#{row.ownerEpoch} AND " + EXACT_OPEN + " AND save_seq=1 AND protocol_version=1 AND source_instance=#{source}")
    int registerOpenFinalSave(@Param("row") PlayerRow row,@Param("data") byte[] data,@Param("digest") byte[] digest,
                             @Param("source") String source,@Param("now") long now);

    /** 存档字节同时清空：内容已在 player_state，收据只留摘要，不给每名玩家多存一份。 */
    @Update("UPDATE player_final_save SET status='APPLIED',data=NULL,applied_at=#{now},next_attempt_at=#{reviewAt},last_error_code='' WHERE player_id=#{playerId} AND owner_epoch=#{epoch} AND " + EXACT_PENDING + " AND payload_digest=#{digest}")
    int markFinalApplied(@Param("playerId") long playerId,@Param("epoch") long epoch,
                         @Param("digest") byte[] digest,@Param("now") long now,@Param("reviewAt") long reviewAt);

    /** 逐字节判断用不上索引，所以同时写状态等值；下一条同理。 */
    @Select("SELECT player_id,owner_epoch FROM player_final_save WHERE work_shard=#{shard} AND status='PENDING' AND " + EXACT_PENDING + " AND next_attempt_at <= #{now} ORDER BY next_attempt_at,player_id,owner_epoch LIMIT #{limit}")
    @ConstructorArgs({@Arg(column="player_id",javaType=long.class),@Arg(column="owner_epoch",javaType=long.class)})
    List<PlayerStore.FinalSaveKey> selectDueFinalSaves(@Param("shard") int shard,@Param("now") long now,@Param("limit") int limit);

    @Update("UPDATE player_final_save SET next_attempt_at=#{next},attempt_count=LEAST(attempt_count+1,9223372036854775806),last_error_code=#{code} WHERE player_id=#{playerId} AND owner_epoch=#{epoch} AND " + EXACT_PENDING)
    int postponeFinalSave(@Param("playerId") long playerId,@Param("epoch") long epoch,
                          @Param("next") long next,@Param("code") String code);

    /** 保留期满的收据。看过的行不是删掉就是把时刻往后推，都离开这个范围，所以每轮只读还没看的。 */
    @Select("SELECT player_id,owner_epoch FROM player_final_save WHERE work_shard=#{shard} AND status IN ('OPEN','APPLIED') AND (" + EXACT_OPEN + " OR " + EXACT_APPLIED + ") AND next_attempt_at <= #{now} LIMIT #{limit}")
    @ConstructorArgs({@Arg(column="player_id",javaType=long.class),@Arg(column="owner_epoch",javaType=long.class)})
    List<PlayerStore.FinalSaveKey> selectExpiredFinalReceipts(@Param("shard") int shard,@Param("now") long now,@Param("limit") int limit);

    /** 调用方已先锁player并证明owner_epoch更大；PENDING永不进入此删除入口。 */
    @Delete("DELETE FROM player_final_save WHERE player_id=#{playerId} AND owner_epoch=#{epoch} AND next_attempt_at <= #{now} AND (" + EXACT_OPEN + " OR " + EXACT_APPLIED + ")")
    int deleteRetiredFinal(@Param("playerId") long playerId,@Param("epoch") long epoch,@Param("now") long now);

    /** 仍是当前归属代的收据：再留一个周期。 */
    @Update("UPDATE player_final_save SET next_attempt_at=#{reviewAt} WHERE player_id=#{playerId} AND owner_epoch=#{epoch} AND next_attempt_at <= #{now} AND (" + EXACT_OPEN + " OR " + EXACT_APPLIED + ")")
    int keepFinalReceipt(@Param("playerId") long playerId,@Param("epoch") long epoch,@Param("now") long now,@Param("reviewAt") long reviewAt);

    /** 批量续约：只续仍由对应 epoch 持有的归属。返回匹配的行数（驱动默认 useAffectedRows=false，即 found rows）。 */
    @Update({"<script>",
            "UPDATE player SET owner_lease_until = #{leaseUntil}",
            " WHERE owner_released = 0 AND (player_id, owner_epoch) IN",
            "<foreach collection='leases' item='l' open='(' separator=',' close=')'>(#{l.playerId}, #{l.ownerEpoch})</foreach>",
            "</script>"})
    int renewOwnerLeases(@Param("leases") List<OwnerLease> leases, @Param("leaseUntil") long leaseUntil);

    /** 这些 (player_id, epoch) 里仍由该 epoch 持有的 player_id。 */
    @Select({"<script>",
            "SELECT player_id FROM player",
            " WHERE owner_released = 0 AND (player_id, owner_epoch) IN",
            "<foreach collection='leases' item='l' open='(' separator=',' close=')'>(#{l.playerId}, #{l.ownerEpoch})</foreach>",
            "</script>"})
    List<Long> selectStillHeld(@Param("leases") List<OwnerLease> leases);

    // ---------------------------------------------------------------- 审计发件箱

    /** 只在存档事务里调用。同一笔存盘重试撞上同一行时保持原样。 */
    @Insert({"<script>",
            "INSERT INTO player_audit_outbox (shard, kind, created_ms, player_id, record_id, payload) VALUES",
            "<foreach collection='entries' item='e' separator=','>",
            "(#{e.shard}, #{e.kind}, #{createdMs}, #{e.playerId}, #{e.recordId}, #{e.payload})</foreach>",
            " ON DUPLICATE KEY UPDATE record_id = VALUES(record_id)",
            "</script>"})
    int insertAuditOutbox(@Param("entries") List<AuditOutboxEntry> entries, @Param("createdMs") long createdMs);

    /** 一个（片, 种类）里最老一行的入箱时刻；没有行返回 null。 */
    @Select("SELECT created_ms FROM player_audit_outbox WHERE shard = #{shard} AND kind = #{kind}"
            + " ORDER BY created_ms, player_id, record_id LIMIT 1")
    Long selectOldestAuditOutboxMs(@Param("shard") int shard, @Param("kind") int kind);

    /** 一个（片, 种类）里还没转发出去的行各是谁的，一行一个；取满 {@code limit} 就是没看全。 */
    @Select("SELECT player_id FROM player_audit_outbox WHERE shard = #{shard} AND kind = #{kind} LIMIT #{limit}")
    List<Long> selectAuditOutboxPlayers(@Param("shard") int shard, @Param("kind") int kind, @Param("limit") int limit);

    /** 一个（片, 种类）里主键在 (createdMs, playerId, recordId) 之后的一批行，从老到新。 */
    @Select("SELECT created_ms, player_id, record_id, payload FROM player_audit_outbox"
            + " WHERE shard = #{shard} AND kind = #{kind} AND created_ms >= #{createdMs}"
            + " AND (created_ms > #{createdMs} OR player_id > #{playerId} OR (player_id = #{playerId} AND record_id > #{recordId}))"
            + " ORDER BY created_ms, player_id, record_id LIMIT #{limit}")
    @ConstructorArgs({
            @Arg(column = "created_ms", javaType = long.class), @Arg(column = "player_id", javaType = long.class),
            @Arg(column = "record_id", javaType = long.class), @Arg(column = "payload", javaType = byte[].class)})
    List<AuditOutboxRow> selectAuditOutboxAfter(@Param("shard") int shard, @Param("kind") int kind,
            @Param("createdMs") long createdMs, @Param("playerId") long playerId, @Param("recordId") long recordId,
            @Param("limit") int limit);

    @Delete({"<script>",
            "DELETE FROM player_audit_outbox WHERE shard = #{shard} AND kind = #{kind} AND (created_ms, player_id, record_id) IN",
            "<foreach collection='rows' item='r' open='(' separator=',' close=')'>(#{r.createdMs}, #{r.playerId}, #{r.recordId})</foreach>",
            "</script>"})
    int deleteAuditOutbox(@Param("shard") int shard, @Param("kind") int kind, @Param("rows") List<AuditOutboxRow> rows);

    // ---------------------------------------------------------------- 实名认证、账号注销与渠道身份

    String ACCOUNT_LIFECYCLE_COLUMNS = "account, real_name_pi, deletion_state, deletion_requested_ms, "
            + "deletion_execute_after_ms, deletion_lease_until_ms, deletion_source";

    @Select("SELECT " + ACCOUNT_LIFECYCLE_COLUMNS + ", 0 AS prev_deleted_ms FROM account WHERE account = #{account}")
    @ConstructorArgs({
            @Arg(column = "account", javaType = String.class),
            @Arg(column = "real_name_pi", javaType = String.class),
            @Arg(column = "deletion_state", javaType = int.class),
            @Arg(column = "deletion_requested_ms", javaType = long.class),
            @Arg(column = "deletion_execute_after_ms", javaType = long.class),
            @Arg(column = "deletion_lease_until_ms", javaType = long.class),
            @Arg(column = "deletion_source", javaType = int.class),
            @Arg(column = "prev_deleted_ms", javaType = long.class)})
    AccountLifecycle selectAccountLifecycle(@Param("account") String account);

    @Select("SELECT " + ACCOUNT_LIFECYCLE_COLUMNS + ", 0 AS prev_deleted_ms FROM account WHERE account = #{account} FOR UPDATE")
    @ConstructorArgs({
            @Arg(column = "account", javaType = String.class),
            @Arg(column = "real_name_pi", javaType = String.class),
            @Arg(column = "deletion_state", javaType = int.class),
            @Arg(column = "deletion_requested_ms", javaType = long.class),
            @Arg(column = "deletion_execute_after_ms", javaType = long.class),
            @Arg(column = "deletion_lease_until_ms", javaType = long.class),
            @Arg(column = "deletion_source", javaType = int.class),
            @Arg(column = "prev_deleted_ms", javaType = long.class)})
    AccountLifecycle selectAccountLifecycleForUpdate(@Param("account") String account);

    @Select("SELECT deletion_state FROM account WHERE account = #{account}")
    Integer selectAccountDeletionState(@Param("account") String account);

    /** 仅在未实名（real_name_pi = ''）时一次性绑定；已实名时影响 0 行。 */
    @Update("UPDATE account SET real_name_pi = #{pi} WHERE account = #{account} AND real_name_pi = ''")
    int setAccountRealNameIfEmpty(@Param("account") String account, @Param("pi") String pi);

    /** 客服重置实名；原已实名则影响 1 行。 */
    @Update("UPDATE account SET real_name_pi = '' WHERE account = #{account} AND real_name_pi <> ''")
    int clearAccountRealName(@Param("account") String account);

    /** 供支付服务按 player_id 读取所属账号的实名 pi。 */
    @Select("SELECT a.real_name_pi FROM player p JOIN account a ON a.account = p.account WHERE p.player_id = #{playerId}")
    String selectRealNamePiByPlayerId(@Param("playerId") long playerId);

    @Update("""
            UPDATE account
               SET deletion_state = 1,
                   deletion_requested_ms = #{requestedMs},
                   deletion_execute_after_ms = #{executeAfterMs},
                   deletion_lease_until_ms = 0,
                   deletion_source = #{source}
             WHERE account = #{account} AND deletion_state = 0
            """)
    int markAccountDeletionPending(@Param("account") String account, @Param("requestedMs") long requestedMs,
                                   @Param("executeAfterMs") long executeAfterMs, @Param("source") int source);

    @Update("""
            UPDATE account
               SET deletion_state = 0,
                   deletion_requested_ms = 0,
                   deletion_execute_after_ms = 0,
                   deletion_lease_until_ms = 0,
                   deletion_source = 0
             WHERE account = #{account} AND deletion_state = 1
            """)
    int cancelAccountDeletionPending(@Param("account") String account);

    @Select("""
            SELECT account FROM account
             WHERE deletion_state IN (1, 2)
               AND deletion_execute_after_ms <= #{nowMs}
               AND deletion_lease_until_ms <= #{nowMs}
             ORDER BY deletion_execute_after_ms, account
             LIMIT #{limit}
            """)
    List<String> selectDueDeletionAccounts(@Param("nowMs") long nowMs, @Param("limit") int limit);

    @Update("""
            UPDATE account
               SET deletion_state = 2,
                   deletion_lease_until_ms = #{leaseUntilMs}
             WHERE account = #{account}
               AND deletion_state IN (1, 2)
               AND deletion_execute_after_ms <= #{nowMs}
               AND deletion_lease_until_ms <= #{nowMs}
            """)
    int claimDeletionAccount(@Param("account") String account, @Param("nowMs") long nowMs,
                             @Param("leaseUntilMs") long leaseUntilMs);

    @Select("SELECT deleted_ms FROM account_deletion_receipt WHERE account_digest = #{digest}")
    Long selectDeletionReceiptMs(@Param("digest") byte[] digest);

    @Insert("""
            INSERT INTO account_deletion_receipt (account_digest, requested_ms, deleted_ms, source)
            VALUES (#{digest}, #{requestedMs}, #{deletedMs}, #{source})
            ON DUPLICATE KEY UPDATE requested_ms = VALUES(requested_ms),
                                    deleted_ms = VALUES(deleted_ms),
                                    source = VALUES(source)
            """)
    int upsertDeletionReceipt(@Param("digest") byte[] digest, @Param("requestedMs") long requestedMs,
                              @Param("deletedMs") long deletedMs, @Param("source") int source);

    @Delete("DELETE FROM account WHERE account = #{account} AND deletion_state = 2")
    int deleteDeletingAccount(@Param("account") String account);

    @Delete("DELETE FROM player_state WHERE player_id = #{playerId}")
    int deletePlayerState(@Param("playerId") long playerId);

    @Delete("DELETE FROM player_final_save WHERE player_id = #{playerId}")
    int deletePlayerFinalSaves(@Param("playerId") long playerId);

    @Delete("DELETE FROM player_name_hold WHERE owner_player_id = #{playerId}")
    int deleteNameHoldsByOwner(@Param("playerId") long playerId);

    @Delete("DELETE FROM player WHERE player_id = #{playerId} AND account = #{account} AND trade_listing_id = 0")
    int deletePlayerForAccount(@Param("playerId") long playerId, @Param("account") String account);

    @Insert("""
            INSERT INTO account_role_removal (player_id, account, owner_revision, started_ms)
            VALUES (#{playerId}, #{account}, #{ownerRevision}, #{startedMs})
            """)
    int insertRoleRemoval(@Param("playerId") long playerId, @Param("account") String account,
                          @Param("ownerRevision") long ownerRevision, @Param("startedMs") long startedMs);

    @Select("SELECT player_id FROM account_role_removal WHERE account = #{account} ORDER BY player_id")
    List<Long> selectRoleRemovals(@Param("account") String account);

    /** 待清名单里账号没在注销（{@code deletion_state} 不是 2）的角色，最老的在前。只看名单最前面 1000 条：清理停摆时名单会一直变长。 */
    @Select("""
            SELECT r.player_id FROM (SELECT player_id, account, started_ms FROM account_role_removal
                                      ORDER BY started_ms, player_id LIMIT 1000) r
              LEFT JOIN account a ON a.account = r.account
             WHERE a.account IS NULL OR a.deletion_state <> 2
             ORDER BY r.started_ms, r.player_id LIMIT #{limit}
            """)
    List<Long> selectRoleRemovalsOutsideDeletion(@Param("limit") int limit);

    @Delete("DELETE FROM account_role_removal WHERE player_id = #{playerId}")
    int deleteRoleRemoval(@Param("playerId") long playerId);

    /** 数到 1 万为止：积压越重越要靠这份读数，不能让它越重越慢。 */
    @Select("""
            SELECT COUNT(*) FROM (SELECT 1 FROM account
                                   WHERE deletion_state IN (1, 2) AND deletion_execute_after_ms <= #{dueBeforeMs} LIMIT 10000) overdue
            """)
    long countDeletionsDueBefore(@Param("dueBeforeMs") long dueBeforeMs);

    /** 待清名单是空的返回 null。 */
    @Select("SELECT started_ms FROM account_role_removal ORDER BY started_ms LIMIT 1")
    Long selectOldestRoleRemovalStart();

    @Insert("""
            INSERT INTO account_channel_identity (account, channel, open_id, updated_at)
            VALUES (#{account}, #{channel}, #{openId}, #{updatedAt})
            ON DUPLICATE KEY UPDATE channel = VALUES(channel),
                                    open_id = CASE WHEN VALUES(open_id) <> '' THEN VALUES(open_id) ELSE open_id END,
                                    updated_at = VALUES(updated_at)
            """)
    int upsertAccountChannelIdentity(@Param("account") String account, @Param("channel") String channel,
                                     @Param("openId") String openId, @Param("updatedAt") long updatedAt);

    @Select("""
            SELECT p.account,
                   COALESCE(c.channel, '') AS channel,
                   COALESCE(c.open_id, '') AS open_id,
                   COALESCE(c.updated_at, 0) AS updated_at
              FROM player p LEFT JOIN account_channel_identity c ON c.account = p.account
             WHERE p.player_id = #{playerId}
            """)
    @ConstructorArgs({
            @Arg(column = "account", javaType = String.class),
            @Arg(column = "channel", javaType = String.class),
            @Arg(column = "open_id", javaType = String.class),
            @Arg(column = "updated_at", javaType = long.class)})
    AccountChannelIdentity selectChannelIdentityByPlayerId(@Param("playerId") long playerId);

    @Select("""
            SELECT account,
                   COALESCE(channel, '') AS channel,
                   COALESCE(open_id, '') AS open_id,
                   COALESCE(updated_at, 0) AS updated_at
              FROM account_channel_identity
             WHERE account = #{account}
            """)
    @ConstructorArgs({
            @Arg(column = "account", javaType = String.class),
            @Arg(column = "channel", javaType = String.class),
            @Arg(column = "open_id", javaType = String.class),
            @Arg(column = "updated_at", javaType = long.class)})
    AccountChannelIdentity selectChannelIdentityByAccount(@Param("account") String account);

    @Delete("DELETE FROM account_channel_identity WHERE account = #{account}")
    int deleteAccountChannelIdentity(@Param("account") String account);

    @Select("SELECT account FROM player WHERE player_id = #{playerId}")
    String selectAccountByPlayerId(@Param("playerId") long playerId);

    @Select("SELECT stage1_tradable_material_used FROM account WHERE account = #{account} FOR UPDATE")
    Integer selectAccountStage1TradableUsedForUpdate(@Param("account") String account);

    @Update("UPDATE account SET stage1_tradable_material_used = #{used} WHERE account = #{account}")
    int updateAccountStage1TradableUsed(@Param("account") String account, @Param("used") int used);

    @Select("SELECT confirmed_units FROM account_role_tradable_quota WHERE account = #{account} AND player_id = #{playerId} FOR UPDATE")
    Integer selectRoleTradableQuotaForUpdate(@Param("account") String account, @Param("playerId") long playerId);

    @Insert("""
            INSERT INTO account_role_tradable_quota (account, player_id, confirmed_units, updated_at)
            VALUES (#{account}, #{playerId}, #{confirmedUnits}, #{updatedAt})
            ON DUPLICATE KEY UPDATE confirmed_units = VALUES(confirmed_units), updated_at = VALUES(updated_at)
            """)
    int upsertRoleTradableQuota(@Param("account") String account, @Param("playerId") long playerId,
                                @Param("confirmedUnits") int confirmedUnits, @Param("updatedAt") long updatedAt);

    @Delete("DELETE FROM account_role_tradable_quota WHERE account = #{account}")
    int deleteAccountRoleTradableQuota(@Param("account") String account);
}
