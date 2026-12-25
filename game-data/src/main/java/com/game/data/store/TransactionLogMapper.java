package com.game.data.store;

import com.game.audit.PaidTo;
import com.game.data.txlog.TransactionLogRow;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;

/**
 * {@code transaction_log} 的读写。无符号列（uint64 / uint32 按位放在 long / int 里）经 {@link UnsignedLongTypeHandler} /
 * {@link UnsignedIntTypeHandler} 绑定与读取：余额的中间值（补缴抵扣链）、调用方给的关联号都可能 ≥ 2^63。
 */
@Mapper
public interface TransactionLogMapper {

    String U64 = "typeHandler=com.game.data.store.UnsignedLongTypeHandler";
    String U32 = "typeHandler=com.game.data.store.UnsignedIntTypeHandler";

    /**
     * 多行插入；主键已存在的行不动（重放幂等）。用 ON DUPLICATE KEY UPDATE 而不是 INSERT IGNORE：
     * 后者在严格模式下会把数据错误降成警告、静默写进截断值。
     *
     * @return 受影响行数（连接串带 useAffectedRows=true 时 = 新插入的行数，重复行计 0）
     */
    @Insert("""
            <script>
            INSERT INTO transaction_log (tx_id, time_ms, reason, kind, from_player, to_player, currency_type, currency_delta,
                balance_before, balance_after, item_uuid, item_config_id, item_quantity, correlation_id, extra, zone_id,
                ingested_at, shard)
            VALUES
            <foreach collection="rows" item="r" separator=",">
                (#{r.txId,""" + U64 + "}, #{r.timeMs}, #{r.reason," + U32 + "}, #{r.kind," + U32 + "}, #{r.fromPlayer," + U64
            + "}, #{r.toPlayer," + U64 + "}, #{r.currencyType," + U32 + "}, #{r.currencyDelta}, #{r.balanceBefore," + U64
            + "}, #{r.balanceAfter," + U64 + "}, #{r.itemUuid," + U64 + "}, #{r.itemConfigId," + U32 + "}, #{r.itemQuantity,"
            + U32 + "}, #{r.correlationId," + U64 + "}, #{r.extra}, #{r.zoneId," + U32 + """
            }, #{ingestedAt}, #{r.shard})
            </foreach>
            ON DUPLICATE KEY UPDATE tx_id = tx_id
            </script>""")
    int insertAll(@Param("rows") List<TransactionLogRow> rows, @Param("ingestedAt") long ingestedAt);

    /**
     * game-data 直写自己的流水（回档 TX_ROLLBACK_RESTORE 等，批次 7.2b）：号是刚从全服租约池发的，用普通 INSERT——撞主键说明号源出了问题，
     * 必须报错让整个写档事务回滚，不能像 Kafka 落库那样按幂等吞掉。
     *
     * @return 受影响行数（= 行数）
     */
    @Insert("""
            <script>
            INSERT INTO transaction_log (tx_id, time_ms, reason, kind, from_player, to_player, currency_type, currency_delta,
                balance_before, balance_after, item_uuid, item_config_id, item_quantity, correlation_id, extra, zone_id,
                ingested_at, shard)
            VALUES
            <foreach collection="rows" item="r" separator=",">
                (#{r.txId,""" + U64 + "}, #{r.timeMs}, #{r.reason," + U32 + "}, #{r.kind," + U32 + "}, #{r.fromPlayer," + U64
            + "}, #{r.toPlayer," + U64 + "}, #{r.currencyType," + U32 + "}, #{r.currencyDelta}, #{r.balanceBefore," + U64
            + "}, #{r.balanceAfter," + U64 + "}, #{r.itemUuid," + U64 + "}, #{r.itemConfigId," + U32 + "}, #{r.itemQuantity,"
            + U32 + "}, #{r.correlationId," + U64 + "}, #{r.extra}, #{r.zoneId," + U32 + """
            }, #{ingestedAt}, #{r.shard})
            </foreach>
            </script>""")
    int insertDirectAll(@Param("rows") List<TransactionLogRow> rows, @Param("ingestedAt") long ingestedAt);

    /**
     * 筛选查询（data-ops-spec §6.5 / §5.2 / §6.4）：给了的等值条件全部 AND；时间窗半开；游标之后；按（时间、流水号）升序取
     * {@code fetch} 行（调用方取 limit+1 判截断，不做 COUNT(*)）。走哪条索引由等值条件决定：玩家 → idx_txlog_from / idx_txlog_to；
     * uuid → idx_txlog_uuid；kind + 配置号 → idx_txlog_item；kind + 币种 → idx_txlog_currency；都没有 → idx_txlog_time。
     * 每条索引在时间前都有分桶号，所以每个桶按序各取 {@code fetch} 行再归并；写成一条 {@code shard IN (…)} 就没有现成的顺序可用，
     * 每翻一页都要把整个时间窗读完再排。
     * 游标条件写成 {@code time_ms >= t AND (time_ms > t OR tx_id > x)}：前半是可走索引的范围条件。
     */
    @Select("""
            <script>
            SELECT * FROM (
            <foreach collection="q.shards" item="shard" separator=" UNION ALL ">
            (SELECT * FROM transaction_log
            <where>
              shard = #{shard}
              <if test="q.fromPlayer != null">AND from_player = #{q.fromPlayer,""" + U64 + """
            }</if>
              <if test="q.toPlayer != null">AND to_player = #{q.toPlayer,""" + U64 + """
            }</if>
              <if test="q.itemUuid != null">AND item_uuid = #{q.itemUuid,""" + U64 + """
            }</if>
              <if test="q.kind != null">AND kind = #{q.kind,""" + U32 + """
            }</if>
              <if test="q.itemConfigId != null">AND item_config_id = #{q.itemConfigId,""" + U32 + """
            }</if>
              <if test="q.currencyType != null">AND currency_type = #{q.currencyType,""" + U32 + """
            }</if>
              <if test="q.acquisitionsOnly">AND to_player &lt;&gt; 0 AND (kind &lt;&gt; 1 OR currency_delta &gt; 0)</if>
              <if test="q.paidToOthers">AND extra LIKE '%""" + PaidTo.MARKER + """
            %'</if>
              <if test="q.reasons != null and !q.reasons.isEmpty()">
                AND reason IN <foreach collection="q.reasons" item="r" open="(" separator="," close=")">#{r}</foreach>
              </if>
              AND time_ms &gt;= #{q.since} AND time_ms &lt; #{q.until}
              <if test="q.afterTimeMs != null">
                AND time_ms &gt;= #{q.afterTimeMs} AND (time_ms &gt; #{q.afterTimeMs} OR tx_id &gt; #{q.afterTxId,""" + U64 + """
            })
              </if>
            </where>
            ORDER BY time_ms, tx_id LIMIT #{q.fetch})
            </foreach>
            ) picked ORDER BY time_ms, tx_id LIMIT #{q.fetch}
            </script>""")
    @Results(id = "transactionLog", value = {
            @Result(column = "tx_id", property = "txId", typeHandler = UnsignedLongTypeHandler.class),
            @Result(column = "reason", property = "reason", typeHandler = UnsignedIntTypeHandler.class),
            @Result(column = "kind", property = "kind", typeHandler = UnsignedIntTypeHandler.class),
            @Result(column = "from_player", property = "fromPlayer", typeHandler = UnsignedLongTypeHandler.class),
            @Result(column = "to_player", property = "toPlayer", typeHandler = UnsignedLongTypeHandler.class),
            @Result(column = "currency_type", property = "currencyType", typeHandler = UnsignedIntTypeHandler.class),
            @Result(column = "balance_before", property = "balanceBefore", typeHandler = UnsignedLongTypeHandler.class),
            @Result(column = "balance_after", property = "balanceAfter", typeHandler = UnsignedLongTypeHandler.class),
            @Result(column = "item_uuid", property = "itemUuid", typeHandler = UnsignedLongTypeHandler.class),
            @Result(column = "item_config_id", property = "itemConfigId", typeHandler = UnsignedIntTypeHandler.class),
            @Result(column = "item_quantity", property = "itemQuantity", typeHandler = UnsignedIntTypeHandler.class),
            @Result(column = "correlation_id", property = "correlationId", typeHandler = UnsignedLongTypeHandler.class),
            @Result(column = "zone_id", property = "zoneId", typeHandler = UnsignedIntTypeHandler.class)})
    List<TransactionLogEntry> query(@Param("q") TransactionLogQuery q);

    /** 某条流水是否已在库里（回灌工具判「库里已有这个号」）。 */
    @Select("SELECT COUNT(*) FROM transaction_log WHERE tx_id = #{txId," + U64 + "}")
    int countById(@Param("txId") long txId);

    /** 保留期清理：删一个桶里早于 {@code before} 的一批流水（走 idx_txlog_time(shard, time_ms)，多副本分桶互斥清理）。 */
    @Delete("DELETE FROM transaction_log WHERE shard = #{shard} AND time_ms < #{before} LIMIT #{limit}")
    int deleteOlderThanInShard(@Param("shard") int shard, @Param("before") long before, @Param("limit") int limit);

    /** 一个桶里还留着的最老一条过期流水的时刻（条件与上面的删除相同，一次索引定位）；没有为 null。 */
    @Select("SELECT time_ms FROM transaction_log WHERE shard = #{shard} AND time_ms < #{before} ORDER BY time_ms LIMIT 1")
    Long oldestExpiredInShard(@Param("shard") int shard, @Param("before") long before);
}
