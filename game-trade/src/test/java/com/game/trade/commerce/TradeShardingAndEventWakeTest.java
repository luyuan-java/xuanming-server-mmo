package com.game.trade.commerce;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.game.common.deadline.Deadline;
import com.game.common.workshard.WorkShard;
import com.game.discovery.asset.ReliableAssetDelivery;
import com.game.player.store.asset.PersistedAssetLedgerReader;
import com.game.proto.trade.TradeCommerceLeg;
import com.game.proto.trade.TradeCommerceWorkflow;
import com.game.proto.trade.TradeRoleIdentity;
import com.game.trade.store.pb.TradeCommerceRow;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 覆盖 2026-11-06（合同 64 片 HRW 分工、无变化不重存不改版本）与 2026-11-10（事件唤醒与 30 秒兜底复查）。 */
class TradeShardingAndEventWakeTest {

    private static final CommerceRules.Policy POLICY = new CommerceRules.Policy(Set.of(10), Set.of(), Set.of(1), false, List.of());

    @Test
    void nextCheckAtMs对纯等待合同排到截止上限一小时_有在途腿或待子单排三十秒兜底() {
        long now = 1_000_000L;
        // 截止在 20 分钟后 -> 排到截止时刻
        TradeCommerceRow soon = TradeCommerceRow.newBuilder().setQuantity(5).setExpiresMs(now + 1_200_000L).build();
        assertThat(CommerceEngine.nextCheckAtMs(soon, TradeCommerceWorkflow.newBuilder().setStage("open").build(), now))
                .isEqualTo(now + 1_200_000L);
        assertThat(CommerceEngine.nextCheckAtMs(soon, TradeCommerceWorkflow.newBuilder().setStage("market_open").build(), now))
                .isEqualTo(now + 1_200_000L);
        assertThat(CommerceEngine.nextCheckAtMs(soon.toBuilder().setFilledQuantity(5).build(),
                TradeCommerceWorkflow.newBuilder().setStage("market_open").build(), now))
                .as("已全部成交的挂单等的是子单，不是玩家").isEqualTo(now + CommerceEngine.INFLIGHT_FALLBACK_RECHECK_MS);
        assertThat(CommerceEngine.nextCheckAtMs(soon, TradeCommerceWorkflow.newBuilder().setStage("wanted_open").build(), now))
                .isEqualTo(now + 1_200_000L);
        assertThat(CommerceEngine.nextCheckAtMs(soon, TradeCommerceWorkflow.newBuilder().setStage("lot_open").build(), now))
                .isEqualTo(now + 1_200_000L);
        assertThat(CommerceEngine.nextCheckAtMs(soon, TradeCommerceWorkflow.newBuilder().setStage("confirm").build(), now))
                .isEqualTo(now + 1_200_000L);

        assertThat(CommerceEngine.nextCheckAtMs(soon.toBuilder().setExpiresMs(now - 1).build(),
                TradeCommerceWorkflow.newBuilder().setStage("rmb_open").build(), now))
                .as("上架中的寄售等的是买家，挂单期限早过了").isEqualTo(now + CommerceEngine.IDLE_RECHECK_MAX_MS);

        // 截止在 5 小时后 -> 最远 1 小时复查
        TradeCommerceRow far = TradeCommerceRow.newBuilder().setExpiresMs(now + 18_000_000L).build();
        assertThat(CommerceEngine.nextCheckAtMs(far, TradeCommerceWorkflow.newBuilder().setStage("open").build(), now))
                .isEqualTo(now + CommerceEngine.IDLE_RECHECK_MAX_MS);

        // 在途腿 / 等子单 / 已发起撤单 -> 30 秒兜底（靠事件唤醒提前）
        assertThat(CommerceEngine.nextCheckAtMs(far, TradeCommerceWorkflow.newBuilder().setStage("deliver").build(), now))
                .isEqualTo(now + CommerceEngine.INFLIGHT_FALLBACK_RECHECK_MS);
        assertThat(CommerceEngine.nextCheckAtMs(far, TradeCommerceWorkflow.newBuilder().setStage("market_wait").build(), now))
                .isEqualTo(now + CommerceEngine.INFLIGHT_FALLBACK_RECHECK_MS);
        assertThat(CommerceEngine.nextCheckAtMs(far,
                TradeCommerceWorkflow.newBuilder().setStage("open").setCancelRequested(true).build(), now))
                .isEqualTo(now + CommerceEngine.INFLIGHT_FALLBACK_RECHECK_MS);
    }

    @Test
    void 合同推进无业务变化时只推迟调度键_不重存不改版本号() throws Exception {
        CommerceStore store = mock(CommerceStore.class);
        long now = 2_000_000L;
        CommerceEngine engine = new CommerceEngine(store, new AtomicLong(500)::incrementAndGet, POLICY, () -> now);

        TradeCommerceWorkflow wf = TradeCommerceWorkflow.newBuilder()
                .setStage("open")
                .setSellerIdentity(TradeRoleIdentity.newBuilder().setAccount("acc-1").setOwnerRevision(1).build())
                .build();
        TradeCommerceRow current = TradeCommerceRow.newBuilder()
                .setCommerceId(77L)
                .setKind(3)
                .setVersion(5L)
                .setStatus(CommerceRules.WAITING)
                .setSellerPlayerId(1001L)
                .setExpiresMs(now + 500_000L)
                .setWorkflowProto(wf.toByteString())
                .build();

        Connection conn = mockConnectionForOwners(now, List.of("acc-1"), List.of(1L));
        when(store.transaction(any(), any())).thenAnswer(inv -> {
            CommerceStore.Transaction<?> tx = inv.getArgument(1);
            return tx.run(conn);
        });
        when(store.lock(conn, 77L)).thenReturn(current);

        TradeCommerceRow result = engine.advance(current, Deadline.after(5000));
        assertThat(result).isEqualTo(current);
        assertThat(result.getVersion()).isEqualTo(5L);
        verify(store).rescheduleUnchanged(conn, 77L, 5L, now + 500_000L);
        verify(store, never()).save(any(), any());
    }

    @Test
    void 市场成交子单结案后在事务外批量唤醒买卖两张母单_转人工不算收尾() throws Exception {
        CommerceStore settled = mock(CommerceStore.class);
        assertThat(advanceFill(settled, CommerceStore.OP_APPLIED).getStatus()).isEqualTo(CommerceRules.SETTLED);
        verify(settled).wakeMany(argThat(ids -> ids.containsAll(List.of(101L, 102L)) && ids.size() == 2), eq(FILL_NOW), any());

        CommerceStore manual = mock(CommerceStore.class);
        assertThat(advanceFill(manual, CommerceStore.OP_REJECTED).getStatus()).isEqualTo(CommerceRules.MANUAL);
        verify(manual, never()).wakeMany(any(), anyLong(), any());
    }

    private static final long FILL_NOW = 3_000_000L;

    /** 推进一张两条发放腿都有结局的成交子单，回推进后的行。 */
    private static TradeCommerceRow advanceFill(CommerceStore store, int sellerOutcome) throws Exception {
        long now = FILL_NOW;
        CommerceEngine engine = new CommerceEngine(store, new AtomicLong(600)::incrementAndGet, POLICY, () -> now);

        TradeCommerceWorkflow wf = TradeCommerceWorkflow.newBuilder()
                .setStage("deliver")
                .setSellerIdentity(TradeRoleIdentity.newBuilder().setAccount("acc-s").setOwnerRevision(1).build())
                .setBuyerIdentity(TradeRoleIdentity.newBuilder().setAccount("acc-b").setOwnerRevision(1).build())
                .addLegs(TradeCommerceLeg.newBuilder().setRole("buyer_credit").setPlayerId(2002L).setStream(4)
                        .setOpId(901L).setOutcome(2).build())
                .addLegs(TradeCommerceLeg.newBuilder().setRole("seller_credit").setPlayerId(2001L).setStream(4)
                        .setOpId(902L).setOutcome(sellerOutcome).build())
                .build();
        TradeCommerceRow child = TradeCommerceRow.newBuilder()
                .setCommerceId(888L)
                .setKind(4)
                .setSide(0)
                .setParentId(101L)
                .setCounterpartyId(102L)
                .setVersion(3L)
                .setStatus(CommerceRules.DELIVERING)
                .setSellerPlayerId(2001L)
                .setBuyerPlayerId(2002L)
                .setWorkflowProto(wf.toByteString())
                .build();

        Connection conn = mockConnectionForOwners(now, List.of("acc-s", "acc-b"), List.of(1L, 1L));
        when(store.transaction(any(), any())).thenAnswer(inv -> {
            CommerceStore.Transaction<?> tx = inv.getArgument(1);
            return tx.run(conn);
        });
        when(store.lock(conn, 888L)).thenReturn(child);
        when(store.save(eq(conn), any())).thenAnswer(inv -> {
            TradeCommerceRow.Builder b = inv.getArgument(1);
            return b.setVersion(b.getVersion() + 1).build();
        });

        return engine.advance(child, Deadline.after(5000));
    }

    @Test
    void 多副本只扫分给自己的片_合同按片号列_指令与收据按玩家号() throws Exception {
        CommerceStore store = mock(CommerceStore.class);
        long now = 4_000_000L;
        var membership = new WorkShard.Membership(30_000L, () -> now);
        membership.setSelf("trade-a");
        membership.updateMembers(List.of("trade-a", "trade-b"));
        CommerceEngine engine = new CommerceEngine(store, new AtomicLong(700)::incrementAndGet, POLICY, () -> now);

        try (var runtime = new CommerceRuntime(engine, mock(ReliableAssetDelivery.class), mock(PersistedAssetLedgerReader.class))
                .withShardMembership(membership)) {
            runtime.tick(Deadline.after(10_000));
            runtime.assetOps().tick();
        }

        verify(store).due(eq(now), eq(100), argThat(f -> partOf(f, "work_shard IN(")));
        verify(store).ackDue(eq(0L), eq(50), argThat(f -> partOf(f, "MOD(player_id,64) IN(")));
        verify(store).pendingOps(eq(now), eq(TradeAssetOpLoop.BATCH), argThat(f -> partOf(f, "MOD(player_id,64) IN(")));
    }

    private static boolean partOf(WorkShard.SqlFilter filter, String condition) {
        return filter.sql().startsWith(condition) && filter.args().size() < WorkShard.SHARDS;
    }

    private static Connection mockConnectionForOwners(long sqlNow, List<String> accounts, List<Long> revs) throws Exception {
        Connection c = mock(Connection.class);
        when(c.unwrap(com.game.common.sql.AuthorityConnection.Fence.class))
                .thenReturn(mock(com.game.common.sql.AuthorityConnection.Fence.class));
        Statement st = mock(Statement.class);
        ResultSet nowRs = mock(ResultSet.class);
        when(c.createStatement()).thenReturn(st);
        when(st.executeQuery(anyString())).thenReturn(nowRs);
        when(nowRs.next()).thenReturn(true);
        when(nowRs.getLong(1)).thenReturn(sqlNow);

        PreparedStatement metaStmt = mock(PreparedStatement.class);
        ResultSet metaRs = mock(ResultSet.class);
        when(metaStmt.executeQuery()).thenReturn(metaRs);
        when(metaRs.next()).thenReturn(true);
        when(metaRs.getString(1)).thenReturn("11111111-1111-1111-1111-111111111111");
        when(metaRs.getString(2)).thenReturn("1");
        when(metaRs.getInt(3)).thenReturn(com.game.common.player.PlayerRouteAuthority.FENCE_SHARDS);

        PreparedStatement zoneStmt = mock(PreparedStatement.class);
        ResultSet zoneRs = mock(ResultSet.class);
        when(zoneStmt.executeQuery()).thenReturn(zoneRs);
        when(zoneRs.next()).thenReturn(false);

        PreparedStatement ownerStmt = mock(PreparedStatement.class);
        ResultSet ownerRs = mock(ResultSet.class);
        when(ownerStmt.executeQuery()).thenReturn(ownerRs);
        java.util.concurrent.atomic.AtomicInteger idx = new java.util.concurrent.atomic.AtomicInteger(-1);
        when(ownerRs.next()).thenAnswer(inv -> idx.incrementAndGet() < accounts.size());
        when(ownerRs.getString(1)).thenAnswer(inv -> accounts.get(idx.get()));
        when(ownerRs.getString(2)).thenAnswer(inv -> Long.toUnsignedString(revs.get(idx.get())));
        when(ownerRs.getString(3)).thenReturn("0");

        when(c.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0, String.class);
            if (sql.contains("FROM route_meta")) {
                return metaStmt;
            }
            if (sql.contains("SELECT zone_id FROM player")) {
                return zoneStmt;
            }
            return ownerStmt;
        });
        return c;
    }
}
