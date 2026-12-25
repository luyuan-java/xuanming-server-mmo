package com.game.trade.store;

import com.game.common.workshard.WorkShard;
import com.game.pbmysql.PbMysql;
import com.game.pbmysql.SchemaMigration;
import com.game.pbmysql.TableOption;
import com.game.trade.store.pb.TradeAssetOpRow;
import com.game.trade.store.pb.TradeCommerceGuardRow;
import com.game.trade.store.pb.TradeCommerceRow;
import com.game.trade.store.pb.TradeFavoriteRow;
import com.game.trade.store.pb.TradeListingRow;
import com.game.trade.store.pb.TradePlayerOpSeqRow;
import com.game.trade.store.pb.TradeSellerCreditRow;
import com.game.trade.store.pb.TradeSellerReviewRow;
import com.game.trade.store.pb.TradeSellerViolationRow;
import com.google.protobuf.Message;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;

/**
 * 聚宝斋全部表的登记（trade-spec §1.1、§5.5、§5.10 第 2 步）：发布步骤 {@code --migrate} 与启动核对用同一份。表定义是 Java 自有的
 * {@code game/trade/trade_tables.proto}，不依赖同步来的 trade_table.proto；表建在部署命名空间库，不建独占库（T2）。
 */
public final class TradeTables {

    /** trade_listing（商品）。 */
    public static final String LISTING = "trade_listing";
    /** trade_favorite（收藏）。 */
    public static final String FAVORITE = "trade_favorite";
    /** trade_asset_op（资产指令待办）。 */
    public static final String ASSET_OP = "trade_asset_op";
    /** trade_seller_credit（卖家店铺信用档案）。 */
    public static final String SELLER_CREDIT = "trade_seller_credit";
    /** trade_seller_review（买家评价凭证）。 */
    public static final String SELLER_REVIEW = "trade_seller_review";
    /** trade_seller_violation（核实违约黑历史）。 */
    public static final String SELLER_VIOLATION = "trade_seller_violation";

    /**
     * TiDB 上按 {@link #PARTITION_COLUMN} 分 64 区的表：每一步托管、交付都写它，后台按同一列分工，分区号就是片号。不分区时到期索引的末尾
     * 落在一个 Region 上。{@code trade_commerce} 不分：盘口、按卖家、按买家、按幂等键的读都不带合同号，分区之后每次要读 64 个分区。
     */
    public static final Set<String> PARTITIONED_BY_PLAYER = Set.of(ASSET_OP);
    /** {@link #PARTITIONED_BY_PLAYER} 的分区列。 */
    public static final String PARTITION_COLUMN = "player_id";

    /** 表名，与 {@link #PROTOTYPES} 一一对应。手写 SQL 里的表名字面量必须与这里（= trade_tables.proto 的 table_name）一致，TradeTablesTest 钉住。 */
    public static final List<String> NAMES = List.of(
            LISTING, FAVORITE, "trade_commerce", "trade_commerce_guard", "trade_player_op_seq", ASSET_OP,
            SELLER_CREDIT, SELLER_REVIEW, SELLER_VIOLATION);

    /** 表消息原型（登记顺序同基线 Tables()）。 */
    public static final List<Message> PROTOTYPES = List.of(
            TradeListingRow.getDefaultInstance(),
            TradeFavoriteRow.getDefaultInstance(),
            TradeCommerceRow.getDefaultInstance(),
            TradeCommerceGuardRow.getDefaultInstance(),
            TradePlayerOpSeqRow.getDefaultInstance(),
            TradeAssetOpRow.getDefaultInstance(),
            TradeSellerCreditRow.getDefaultInstance(),
            TradeSellerReviewRow.getDefaultInstance(),
            TradeSellerViolationRow.getDefaultInstance());

    private TradeTables() {
    }

    /** 登记了全部表的 pbmysql 实例（不碰库）。 */
    public static PbMysql registry() {
        PbMysql db = new PbMysql();
        for (int i = 0; i < NAMES.size(); i++) {
            db.register(PROTOTYPES.get(i), PARTITIONED_BY_PLAYER.contains(NAMES.get(i))
                    ? new TableOption[] {TableOption.withTiDBHashPartitions(PARTITION_COLUMN, WorkShard.SHARDS)}
                    : new TableOption[0]);
        }
        return db;
    }

    /** 启动核对：只读、限时、不建表（见 {@link SchemaMigration}）。 */
    public static PbMysql sync(DataSource dataSource) {
        PbMysql db = registry();
        SchemaMigration.verify("game-trade", dataSource, List.of(db));
        return db;
    }
}
