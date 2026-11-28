package com.game.trade.commerce;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.game.common.GameNamespace;
import com.game.common.deadline.Deadline;
import com.game.discovery.RedisKeys;
import com.game.proto.common.base.CurrencyType;
import com.game.proto.trade.CreateConsignmentRequest;
import com.game.proto.trade.PlaceMarketOrderRequest;
import com.game.proto.trade.TradeAssetSelection;
import com.game.proto.trade.TradeMarketView;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;

/** Batch B1 集市在售挂单上限单测：普通 10 单 / 仙途轻享卡 20 单、SQL 锁内拦截 ORDER_LIMIT 与 Redis 探针 fail-safe。 */
class MarketListingLimitTest {

    private static final int GOLD = CurrencyType.CURRENCY_TYPE_GOLD_VALUE;
    private static final int ITEM_ID = 3001;

    private static CommerceRules.Policy testPolicy() {
        TradeMarketView market = TradeMarketView.newBuilder()
                .setMarketId(1)
                .setItemConfigId(ITEM_ID)
                .setCurrencyType(GOLD)
                .build();
        return new CommerceRules.Policy(Set.of(ITEM_ID), Set.of(), Set.of(GOLD), true, List.of(market));
    }

    private static Connection mockTxConnection(int activeListingRows, AtomicInteger capturedLimitParam) throws Exception {
        Connection conn = mock(Connection.class);
        when(conn.getAutoCommit()).thenReturn(false);
        when(conn.unwrap(com.game.common.sql.AuthorityConnection.Fence.class)).thenReturn(() -> {});

        PreparedStatement metaStmt = mock(PreparedStatement.class);
        ResultSet metaRs = mock(ResultSet.class);
        when(metaStmt.executeQuery()).thenReturn(metaRs);
        when(metaRs.next()).thenReturn(true, false);
        when(metaRs.getString(1)).thenReturn("11111111-1111-1111-1111-111111111111");
        when(metaRs.getString(2)).thenReturn("1");
        when(metaRs.getInt(3)).thenReturn(com.game.common.player.PlayerRouteAuthority.FENCE_SHARDS);

        PreparedStatement emptyStmt = mock(PreparedStatement.class);
        ResultSet emptyRs = mock(ResultSet.class);
        when(emptyStmt.executeQuery()).thenReturn(emptyRs);
        when(emptyRs.next()).thenReturn(false);

        PreparedStatement lockOwnerStmt = mock(PreparedStatement.class);
        ResultSet lockOwnerRs = mock(ResultSet.class);
        when(lockOwnerStmt.executeQuery()).thenReturn(lockOwnerRs);
        when(lockOwnerRs.next()).thenReturn(true, false);
        when(lockOwnerRs.getString(1)).thenReturn("1");
        when(lockOwnerRs.getString(2)).thenReturn("0");

        PreparedStatement identityStmt = mock(PreparedStatement.class);
        ResultSet identityRs = mock(ResultSet.class);
        when(identityStmt.executeQuery()).thenReturn(identityRs);
        when(identityRs.next()).thenReturn(true, false);
        when(identityRs.getString(1)).thenReturn("acc-test");
        when(identityRs.getString(2)).thenReturn("1");

        PreparedStatement countStmt = mock(PreparedStatement.class);
        ResultSet countRs = mock(ResultSet.class);
        AtomicInteger remaining = new AtomicInteger(activeListingRows);
        when(countRs.next()).thenAnswer(inv -> remaining.getAndDecrement() > 0);
        when(countStmt.executeQuery()).thenReturn(countRs);
        org.mockito.Mockito.doAnswer(inv -> {
            capturedLimitParam.set(inv.getArgument(1));
            return null;
        }).when(countStmt).setInt(org.mockito.ArgumentMatchers.eq(4), org.mockito.ArgumentMatchers.anyInt());

        PreparedStatement insertStmt = mock(PreparedStatement.class);
        when(insertStmt.executeUpdate()).thenReturn(1);

        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("FROM route_meta")) {
                return metaStmt;
            }
            if (sql.startsWith("SELECT zone_id FROM player")) {
                return emptyStmt;
            }
            if (sql.startsWith("SELECT owner_revision,trade_listing_id FROM player")) {
                return lockOwnerStmt;
            }
            if (sql.startsWith("SELECT account,owner_revision FROM player")) {
                return identityStmt;
            }
            if (sql.contains("SELECT commerce_id FROM trade_commerce")) {
                assertThat(sql).contains("kind IN (3,4)").contains("parent_id=0").contains("FOR UPDATE");
                return countStmt;
            }
            if (sql.startsWith("INSERT INTO trade_commerce")) {
                return insertStmt;
            }
            return identityStmt;
        });
        return conn;
    }

    @Test
    void 挂单上限随仙途轻享卡从10单扩至20单_探针异常时安全回落10单() {
        CommerceStore store = mock(CommerceStore.class);
        CommerceEngine base = new CommerceEngine(store, new AtomicLong(1)::getAndIncrement, testPolicy(), () -> 1000L);
        assertThat(base.marketListingLimit(1001L)).isEqualTo(CommerceEngine.BASE_MARKET_LISTING_LIMIT);

        CommerceEngine withCard = base.withAfkPassActive(pid -> pid == 1002L);
        assertThat(withCard.marketListingLimit(1001L)).isEqualTo(10);
        assertThat(withCard.marketListingLimit(1002L)).isEqualTo(20);

        CommerceEngine throwingProbe = base.withAfkPassActive(pid -> {
            throw new IllegalStateException("redis down");
        });
        assertThat(throwingProbe.marketListingLimit(1002L)).isEqualTo(10);
    }

    @Test
    @SuppressWarnings("unchecked")
    void Redis轻享卡探针核对过期时间且缺键损坏异常一律回false() {
        RedissonClient redis = mock(RedissonClient.class);
        RedisKeys keys = new RedisKeys(GameNamespace.of("game"));
        RBucket<String> activeBucket = mock(RBucket.class);
        RBucket<String> expiredBucket = mock(RBucket.class);
        RBucket<String> brokenBucket = mock(RBucket.class);
        when(redis.getBucket(keys.playerAfkPass(101L), StringCodec.INSTANCE)).thenReturn((RBucket) activeBucket);
        when(redis.getBucket(keys.playerAfkPass(102L), StringCodec.INSTANCE)).thenReturn((RBucket) expiredBucket);
        when(redis.getBucket(keys.playerAfkPass(103L), StringCodec.INSTANCE)).thenReturn((RBucket) brokenBucket);
        when(activeBucket.get()).thenReturn("2000");
        when(expiredBucket.get()).thenReturn("1000");
        when(brokenBucket.get()).thenThrow(new RuntimeException("timeout"));

        var probe = CommerceConfiguration.afkPassActiveProbe(redis, keys, () -> 1500L);
        assertThat(probe.test(101L)).isTrue();
        assertThat(probe.test(102L)).isFalse();
        assertThat(probe.test(103L)).isFalse();
        assertThat(probe.test(0L)).isFalse();
        assertThat(CommerceConfiguration.afkPassActiveProbe(null, keys, () -> 1500L).test(101L)).isFalse();
    }

    @Test
    void 事务锁内寄售与市场挂单严格执行10单与20单上限并回ORDER_LIMIT() throws Exception {
        CommerceStore store = mock(CommerceStore.class);
        AtomicInteger activeRows = new AtomicInteger(10);
        AtomicInteger capturedLimit = new AtomicInteger(0);
        when(store.transaction(any(), any())).thenAnswer(inv -> {
            CommerceStore.Transaction<?> work = inv.getArgument(1);
            Connection conn = mockTxConnection(activeRows.get(), capturedLimit);
            return work.run(conn);
        });

        CommerceEngine engine = new CommerceEngine(
                store, new AtomicLong(1000L)::incrementAndGet, testPolicy(), () -> 1_760_000_000_000L)
                .withAfkPassActive(pid -> pid == 1002L);
        Deadline deadline = Deadline.after(10_000);

        // 普通玩家 1001 已有 10 单：寄售与市场单均被 ORDER_LIMIT 拦截，且 SQL LIMIT=10
        assertThatThrownBy(() -> engine.consignment(1001L, CreateConsignmentRequest.newBuilder()
                .setClientRequestId("req-c-1001-11")
                .setAssets(TradeAssetSelection.newBuilder().putItems(ITEM_ID, 1))
                .setPrice(100L).setCurrencyType(GOLD).setDurationMs(3600_000L).build(), deadline))
                .isInstanceOf(CommerceRules.Refusal.class)
                .extracting(e -> ((CommerceRules.Refusal) e).tip())
                .isEqualTo(CommerceRules.ORDER_LIMIT);
        assertThat(capturedLimit.get()).isEqualTo(10);

        assertThatThrownBy(() -> engine.market(1001L, PlaceMarketOrderRequest.newBuilder()
                .setClientRequestId("req-m-1001-11")
                .setMarketId(1).setItemConfigId(ITEM_ID).setSideValue(2)
                .setUnitPrice(100L).setQuantity(1).setCurrencyType(GOLD).build(), deadline))
                .isInstanceOf(CommerceRules.Refusal.class)
                .extracting(e -> ((CommerceRules.Refusal) e).tip())
                .isEqualTo(CommerceRules.ORDER_LIMIT);
        assertThat(capturedLimit.get()).isEqualTo(10);

        // 轻享卡玩家 1002 已有 19 单：放行建单，且 SQL LIMIT=20
        activeRows.set(19);
        var created = engine.market(1002L, PlaceMarketOrderRequest.newBuilder()
                .setClientRequestId("req-m-1002-20")
                .setMarketId(1).setItemConfigId(ITEM_ID).setSideValue(2)
                .setUnitPrice(100L).setQuantity(1).setCurrencyType(GOLD).build(), deadline);
        assertThat(created.getCommerceId()).isPositive();
        assertThat(capturedLimit.get()).isEqualTo(20);
        verify(store, org.mockito.Mockito.atLeastOnce()).transaction(any(), any());

        // 轻享卡玩家 1002 已有 20 单：触发 ORDER_LIMIT
        activeRows.set(20);
        assertThatThrownBy(() -> engine.consignment(1002L, CreateConsignmentRequest.newBuilder()
                .setClientRequestId("req-c-1002-21")
                .setAssets(TradeAssetSelection.newBuilder().putItems(ITEM_ID, 1))
                .setPrice(100L).setCurrencyType(GOLD).setDurationMs(3600_000L).build(), deadline))
                .isInstanceOf(CommerceRules.Refusal.class)
                .extracting(e -> ((CommerceRules.Refusal) e).tip())
                .isEqualTo(CommerceRules.ORDER_LIMIT);
        assertThat(capturedLimit.get()).isEqualTo(20);
    }
}
