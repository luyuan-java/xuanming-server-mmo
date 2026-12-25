package com.game.trade.commerce;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.deadline.Deadline;
import com.game.trade.dispatch.TradeWorkerPool;
import com.game.trade.store.pb.TradeAssetOpRow;
import com.game.trade.store.pb.TradeFavoriteRow;
import com.game.trade.store.pb.TradePlayerOpSeqRow;
import com.game.trade.store.pb.TradeSellerCreditRow;
import com.game.trade.store.pb.TradeSellerReviewRow;
import com.game.trade.store.pb.TradeSellerViolationRow;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 删角收尾（对照 Go {@code role_fence_purge_tidb_test.go}）。 */
class TradeInternalServiceProviderTest {

    private final TradeH2 db = new TradeH2();

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    @Test
    void 删收藏与信用档案_写过的评价只留评分与订单号_交易凭证与别人的不动() throws Exception {
        db.player(12); // 11 已删
        for (long[] favorite : new long[][] {{11, 501}, {11, 502}, {12, 501}}) {
            db.insert("trade_favorite", TradeFavoriteRow.newBuilder().setPlayerId(favorite[0]).setListingId(favorite[1]).build());
        }
        db.insert("trade_player_op_seq", TradePlayerOpSeqRow.newBuilder().setPlayerId(11).setStream(3).setNextSeq(2).setEpoch(1).build());
        db.insert("trade_asset_op", TradeAssetOpRow.newBuilder().setOpId(51).setPlayerId(11).setSeq(1).setStatus(2).build());
        for (long seller : new long[] {11, 12}) {
            db.insert("trade_seller_credit", TradeSellerCreditRow.newBuilder().setSellerPlayerId(seller).setOwnerRevision(1)
                    .setOwnerAccount("account-" + seller).setLastIp("192.0.2." + seller).build());
        }
        db.insert("trade_seller_review", review("commerce:1", 12, 11).build());
        db.insert("trade_seller_review", review("commerce:2", 11, 12).build());
        db.insert("trade_seller_violation", TradeSellerViolationRow.newBuilder().setCommerceId(61).setSellerPlayerId(11)
                .setSellerOwnerRevision(1).setSellerAccount("account-11").build());

        for (int round = 0; round < 2; round++) { // 第二次没有可删的，照样成功
            assertThat(purge(11)).isTrue();
            assertThat(db.count("SELECT COUNT(*) FROM trade_favorite WHERE player_id=11")).isZero();
            assertThat(db.count("SELECT COUNT(*) FROM trade_favorite WHERE player_id=12")).isEqualTo(1);
            assertThat(db.count("SELECT COUNT(*) FROM trade_player_op_seq WHERE player_id=11")).as("seq 行永不删除").isEqualTo(1);
            assertThat(db.count("SELECT COUNT(*) FROM trade_asset_op WHERE player_id=11")).as("资产指令是对账记录").isEqualTo(1);
            assertThat(db.count("SELECT COUNT(*) FROM trade_seller_credit WHERE seller_player_id=11")).isZero();
            assertThat(db.count("SELECT COUNT(*) FROM trade_seller_credit WHERE seller_player_id=12")).isEqualTo(1);
            assertThat(db.count("SELECT COUNT(*) FROM trade_seller_review WHERE order_id='commerce:1' AND rating=1 "
                    + "AND buyer_account='' AND buyer_ip='' AND buyer_device_id='' AND comment=''")).isEqualTo(1);
            assertThat(db.count("SELECT COUNT(*) FROM trade_seller_review WHERE order_id='commerce:2' AND buyer_account='account-12'"))
                    .as("别人写给他的评价不动").isEqualTo(1);
            assertThat(db.count("SELECT COUNT(*) FROM trade_seller_violation WHERE commerce_id=61")).as("违约凭证是纠纷证据").isEqualTo(1);
        }
    }

    @Test
    void 评价清满一批就回还有剩_接着调到清完() throws Exception {
        int reviews = SellerCreditService.FORGET_BATCH_ROWS + 1;
        for (int n = 0; n < reviews; n++) {
            db.insert("trade_seller_review", review("commerce:" + n, 12, 11).build());
        }
        assertThat(purge(11)).isFalse();
        assertThat(db.count("SELECT COUNT(*) FROM trade_seller_review WHERE buyer_account=''")).isEqualTo(SellerCreditService.FORGET_BATCH_ROWS);
        assertThat(purge(11)).isTrue();
        assertThat(db.count("SELECT COUNT(*) FROM trade_seller_review WHERE buyer_account='' AND rating=1")).isEqualTo(reviews);
    }

    @Test
    void 角色还在就报错_一行不动() throws Exception {
        db.player(11);
        db.insert("trade_favorite", TradeFavoriteRow.newBuilder().setPlayerId(11).setListingId(501).build());
        assertThatThrownBy(() -> purge(11)).isInstanceOf(IllegalStateException.class);
        assertThat(db.count("SELECT COUNT(*) FROM trade_favorite")).isEqualTo(1);
    }

    @Test
    void 清不下去就以异常完成_不回还有剩() throws Exception {
        db.player(11);
        Duration wait = Duration.ofSeconds(20);
        var workers = new TradeWorkerPool(1, 1, wait);
        var provider = new TradeInternalServiceProvider(db.source, workers);
        assertThat(provider.purgeRemovedRole(11)).as("角色还在").failsWithin(wait)
                .withThrowableOfType(ExecutionException.class).withCauseInstanceOf(IllegalStateException.class);
        workers.close();
        assertThat(provider.purgeRemovedRole(11)).as("线程池不收").failsWithin(wait)
                .withThrowableOfType(ExecutionException.class).withCauseInstanceOf(RejectedExecutionException.class);
    }

    private boolean purge(long player) throws SQLException {
        return db.store.transaction(Deadline.after(20_000), c -> TradeInternalServiceProvider.purgeTx(c, player));
    }

    private static TradeSellerReviewRow.Builder review(String orderId, long seller, long buyer) {
        return TradeSellerReviewRow.newBuilder().setOrderId(orderId).setSellerPlayerId(seller).setSellerOwnerRevision(1)
                .setBuyerPlayerId(buyer).setBuyerAccount("account-" + buyer).setBuyerIp("192.0.2." + buyer)
                .setBuyerDeviceId("dev-" + buyer).setRating(1).setComment("good");
    }
}
