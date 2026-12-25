package com.game.guild.activity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.game.api.MatchInternalService;
import com.game.common.GameNamespace;
import com.game.common.KafkaNames;
import com.game.common.deadline.Deadline;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.guild.rules.GuildLimits;
import com.game.guild.store.GuildActivityStore;
import com.game.proto.BattleActivityContext;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.eBattleActivityKind;
import com.game.proto.match.CancelActivityBattleRequest;
import com.game.proto.match.CancelActivityBattleResponse;
import com.game.proto.match.MatchMode;
import com.game.proto.match.StartActivityBattleRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/** 恢复单条失败不阻断其他原件；未证明的战报不释放ACTIVE；大厅变了、结算入账了才告诉名单上的人，重放不推。 */
class GuildActivityRuntimeTest {
    private static final String SECRET = "trial-cancellation-fixture-0000000000000000001";
    private static final long NOW = 123456789;
    private static final StartActivityBattleRequest LAUNCH = StartActivityBattleRequest.newBuilder()
            .setRequestId(101).setBattleConfigId(7).addMemberPlayerIds(3).addMemberPlayerIds(9)
            .setActivityContext(BattleActivityContext.newBuilder().setKind(eBattleActivityKind.BATTLE_ACTIVITY_KIND_GUILD_TRIAL)
                    .setGuildId(11).setLaunchRequestId(101)).build();

    private final GuildActivityStore store = mock(GuildActivityStore.class);
    private final MatchInternalService match = mock(MatchInternalService.class);
    private final ActivityEffects effects = mock(ActivityEffects.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final GuildActivityRuntime runtime = new GuildActivityRuntime(store, new KafkaNames(GameNamespace.of("game")),
            "127.0.0.1:1", 1, false, true, meters, effects,
            new GuildTrialCancellation(SECRET, () -> NOW));

    private BattleResultEvent event(long id) {
        return BattleResultEvent.newBuilder().setBattleId(id)
                .setActivityContext(BattleActivityContext.newBuilder().setKindValue(1).setGuildId(11)).build();
    }
    private void pending(long... ids) throws Exception {
        when(store.unsettled(any(), anyLong())).thenReturn(java.util.Arrays.stream(ids)
                .mapToObj(id -> new GuildActivityStore.Battle(id, 11, new byte[0], 1)).toList());
        ReflectionTestUtils.setField(runtime, "running", true);
    }
    private static ConsumerRecord<String, byte[]> record(byte[] value) {
        return new ConsumerRecord<>("results", 3, 42, "7", value);
    }

    @Test void 未证明战报不调用隔离() throws Exception {
        var event = event(1);
        doThrow(new GuildActivityStore.UnprovenResult("残缺终局")).when(store).settle(eq(event), anyLong(), any());
        assertThrows(GuildActivityStore.UnprovenResult.class, () -> runtime.settle(event));
        verify(store, never()).poisonBattle(anyLong(), anyString(), anyInt(), anyLong(), any(), anyLong(), any());
    }

    @Test void 真正终局的确定性失败隔离原件且不推送() throws Exception {
        var event = event(1);
        doThrow(new GuildActivityStore.InvalidResult("已验证但奖励配置错误")).when(store).settle(eq(event), anyLong(), any());
        assertFalse(runtime.settle(event));
        verify(store).poisonBattle(eq(1L), anyString(), anyInt(), anyLong(), aryEq(event.toByteArray()), anyLong(), any());
        verifyNoInteractions(effects);
    }

    @Test void 结算入账后按入账结果告诉参战的人_重放不推() throws Exception {
        var event = event(1).toBuilder();
        event.getActivityContextBuilder().setInitiatorPlayerId(3);
        when(store.settle(eq(event.build()), anyLong(), any())).thenReturn(
                Optional.of(new GuildActivityStore.Settled(List.of(3L, 9L), List.of(9L), true)), Optional.empty());
        runtime.settle(event.build());
        runtime.settle(event.build());
        verify(effects).trialSettled(11, 3, List.of(3L, 9L), List.of(9L), true);
        verifyNoMoreInteractions(effects);
    }

    @Test void 隔离写入失败就报错_位点留在原处() throws Exception {
        var event = event(1);
        doThrow(new GuildActivityStore.InvalidResult("已验证但配置错误")).when(store).settle(eq(event), anyLong(), any());
        doThrow(new SQLException("隔离事务失败")).when(store).poisonBattle(anyLong(), anyString(), anyInt(), anyLong(), any(), anyLong(), any());
        assertThrows(SQLException.class, () -> runtime.settle(event));
    }

    @Test void 首条归档读取失败仍推进水位并结算同批下一条() throws Exception {
        pending(1, 2);
        var second = event(2);
        when(store.completedResult(eq(1L), any())).thenThrow(new SQLException("读取失败"));
        when(store.completedResult(eq(2L), any())).thenReturn(second);
        runtime.tick();
        var order = inOrder(store);
        order.verify(store).deferBattleInspection(eq(1L), anyLong(), any());
        order.verify(store).completedResult(eq(1L), any());
        order.verify(store).deferBattleInspection(eq(2L), anyLong(), any());
        order.verify(store).completedResult(eq(2L), any());
        order.verify(store).settle(eq(second), anyLong(), any());
        verify(store, never()).expireBattle(anyLong(), anyLong(), any());
        verifyNoInteractions(match);
    }

    @Test void 首条未证明战报和排序写入故障均不阻断下一条() throws Exception {
        pending(1, 2, 3);
        doThrow(new SQLException("水位写入失败")).when(store).deferBattleInspection(eq(1L), anyLong(), any());
        var incomplete = event(2);
        when(store.completedResult(eq(2L), any())).thenReturn(incomplete);
        doThrow(new GuildActivityStore.UnprovenResult("终局缺字段")).when(store).settle(eq(incomplete), anyLong(), any());
        var valid = event(3);
        when(store.completedResult(eq(3L), any())).thenReturn(valid);
        runtime.tick();
        verify(store).settle(eq(valid), anyLong(), any());
    }

    @Test void 开战恢复与退避同时失败不阻断下一份原件() throws Exception {
        pending();
        when(store.launches(any(), anyLong())).thenReturn(List.of(1L, 2L));
        doThrow(new SQLException("原件暂不可读")).when(store).leaseLaunch(eq(1L), anyLong(), any());
        doThrow(new SQLException("退避暂不可写")).when(store).deferLaunch(eq(1L), anyLong(), any());
        runtime.tick();
        verify(store).leaseLaunch(eq(2L), anyLong(), any());
    }

    @Test void 没有终局原件的局收到作废回执后全名单各推一次_重放不再推() throws Exception {
        pending(99);
        when(store.battleLaunch(eq(99L), any())).thenReturn(new GuildActivityStore.Launch(101, 11, 0, LAUNCH));
        when(match.cancelActivityBattle(any())).thenAnswer(call -> {
            CancelActivityBattleRequest request = call.getArgument(0);
            return CompletableFuture.completedFuture(ServiceCallSignatures.sign(GuildTrialCancellation.METHOD + "/reply",
                    CancelActivityBattleResponse.newBuilder().setBattleId(99).setFormationState(5)
                            .setRequestDigest(ServiceCallSignatures.digest(request)).build(), "match", SECRET, NOW));
        });
        when(store.completeCancellation(any(), any(), anyLong(), any())).thenReturn(true, false);
        ReflectionTestUtils.setField(runtime, "match", match);

        runtime.tick();
        verify(store).expireBattle(eq(99L), anyLong(), any());
        verify(effects).trialRosterChanged(11, 0, List.of(3L, 9L));

        runtime.tick();
        verify(store, times(2)).completeCancellation(any(), any(), anyLong(), any());
        verifyNoMoreInteractions(effects);
    }

    @Test void 到期邀请每收掉一间就推一次全名单() throws Exception {
        pending();
        doAnswer(call -> {
            Consumer<GuildActivityStore.EndedLobby> closed = call.getArgument(2);
            closed.accept(new GuildActivityStore.EndedLobby(11, List.of(7L, 8L)));
            closed.accept(new GuildActivityStore.EndedLobby(12, List.of(9L)));
            return null;
        }).when(store).expireDueLobbies(anyLong(), any(), any());
        runtime.tick();
        verify(effects).trialRosterChanged(11, 0, List.of(7L, 8L));
        verify(effects).trialRosterChanged(12, 0, List.of(9L));
    }

    @Test void 江湖生死状终局路由到帮派恩怨墙结算器() throws Exception {
        List<BattleResultEvent> seen = new ArrayList<>();
        runtime.setJianghuGrudgeSettler(seen::add);
        BattleResultEvent duel = BattleResultEvent.newBuilder()
                .setBattleId(909L).setMatchMode(MatchMode.MATCH_MODE_JIANGHU_DUEL_VALUE).build();
        runtime.processResult(record(duel.toByteArray()));
        assertEquals(List.of(duel), seen);
        verifyNoInteractions(store);
    }

    @Test void 结算器没装配就报错_不能让消费循环确认位点() {
        var war = BattleResultEvent.newBuilder().setBattleId(5)
                .setActivityContext(BattleActivityContext.newBuilder().setKind(eBattleActivityKind.BATTLE_ACTIVITY_KIND_GUILD_WAR)).build();
        var duel = BattleResultEvent.newBuilder().setBattleId(6).setMatchMode(MatchMode.MATCH_MODE_JIANGHU_DUEL_VALUE).build();
        for (var result : List.of(war, duel))
            assertThrows(IllegalStateException.class, () -> runtime.processResult(record(result.toByteArray())));
    }

    @Test void 结束早于重放窗口的战果不再入账() throws Exception {
        long finished = System.currentTimeMillis() - GuildLimits.RESULT_REPLAY_WINDOW_MS;
        runtime.processResult(record(event(1).toBuilder().setFinishedAtMs(finished - 60_000).build().toByteArray()));
        verifyNoInteractions(store);
        var inside = event(2).toBuilder().setFinishedAtMs(finished + 60_000).build();
        runtime.processResult(record(inside.toByteArray()));
        verify(store).settle(eq(inside), anyLong(), any());
    }

    @Test void 解不开的和空的当场隔离_留下原件与位点并计数() throws Exception {
        assertFalse(runtime.processResult(record(new byte[] {(byte) 0x80})));
        assertFalse(runtime.processResult(record(null)));
        verify(store).poison(eq("results"), eq(3), eq(42L), aryEq(new byte[] {(byte) 0x80}), anyLong(), any());
        verify(store).poison(eq("results"), eq(3), eq(42L), aryEq(new byte[0]), anyLong(), any());
        assertEquals(2, meters.get("game_guild_activity_background_total").tags("stage", "quarantine", "outcome", "ok").counter().count());
    }

    @Test void 点名重来的隔离原件_结成才删_不成的撤掉点名不挡下一条() throws Exception {
        List<BattleResultEvent> settled = new ArrayList<>();
        runtime.setGuildWarSettler(settled::add);
        var war = event(5).toBuilder();
        war.getActivityContextBuilder().setKind(eBattleActivityKind.BATTLE_ACTIVITY_KIND_GUILD_WAR);
        var failing = new GuildActivityStore.Quarantined("results", 0, 8, event(4).toByteArray());
        var rejectedAgain = new GuildActivityStore.Quarantined("results", 0, 9, event(6).toByteArray());
        var fixed = new GuildActivityStore.Quarantined("results", 1, 7, war.build().toByteArray());
        when(store.replayRequested(anyInt(), any())).thenReturn(List.of(failing, rejectedAgain, fixed));
        doThrow(new SQLException("还是结不了")).when(store).settle(eq(event(4)), anyLong(), any());
        doThrow(new GuildActivityStore.InvalidResult("战报本身就是坏的")).when(store).settle(eq(event(6)), anyLong(), any());

        runtime.replayQuarantined(Deadline.after(5_000));

        assertEquals(List.of(war.build()), settled);
        verify(store).finishReplay(same(failing), eq(false), any());
        verify(store).finishReplay(same(rejectedAgain), eq(false), any());
        verify(store).finishReplay(same(fixed), eq(true), any());
    }
}
