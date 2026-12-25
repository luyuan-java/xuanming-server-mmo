package com.game.gateway.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.game.api.proto.GateNodeInfo;
import com.game.discovery.gate.GateSource;
import com.game.gateway.store.ZoneRow;
import com.game.gateway.zone.ZoneDirectory;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** 放行循环：只有主放行；预算 = 容量 − 在线；按段放、段间把已分人数算进 gate 负载；只放开放的区；出错（含 Error）不抛。存储是替身。 */
class QueueDispatcherTest {

    private static GateNodeInfo gate(int node, int players) {
        return GateNodeInfo.newBuilder().setZoneId(1).setNodeId(node).setInstanceId("g" + node)
                .setClientHost("10.0.0." + node).setClientPort(11000 + node).setPlayerCount(players).build();
    }

    private static ZoneDirectory zones(int capacity) {
        return new ZoneDirectory(() -> List.of(
                new ZoneRow(1, "一区", 0, capacity, "", null, true, 1, 0, 0),
                new ZoneRow(2, "二区", 1, capacity, "维护", null, false, 2, 0, 0)), System::nanoTime);
    }

    private final LoginQueue queue = mock(LoginQueue.class);
    private final GateSource gates = mock(GateSource.class);
    private final AtomicLong admits = new AtomicLong();

    private static QueueDispatcher.Leadership always() {
        return leaderWhen(() -> true);
    }

    private static QueueDispatcher.Leadership leaderWhen(BooleanSupplier condition) {
        return new QueueDispatcher.Leadership() {
            @Override
            public boolean holdOrAcquire() {
                return condition.getAsBoolean();
            }

            @Override
            public void release() {
            }
        };
    }

    private QueueDispatcher dispatcher(int capacity, QueueDispatcher.Leadership leadership) {
        return new QueueDispatcher(queue, new QueueCapacity(1.5), zones(capacity), gates, leadership, admits::addAndGet);
    }

    @Test
    void 预算等于容量减在线_弹出不足一段就停() {
        when(queue.queueLength(1)).thenReturn(5L);
        when(gates.listGates(1)).thenReturn(List.of(gate(1, 4), gate(2, 3)));
        when(queue.dispatch(eq(1), anyLong(), anyInt(), any())).thenReturn(new LoginQueue.Dispatched(2, 1));
        QueueDispatcher dispatcher = dispatcher(10, always());

        dispatcher.tick();

        verify(queue, times(1)).dispatch(1, 3, QueueDispatcher.CHUNK, gate(2, 3));
        assertThat(admits.get()).as("过期条目不计").isEqualTo(2);
        verify(queue, never()).queueLength(2);
        assertThat(dispatcher.isLeader()).isTrue();
    }

    @Test
    void 一轮按段摊到各gate_已分人数算进负载() {
        when(queue.queueLength(1)).thenReturn(120L);
        when(gates.listGates(1)).thenReturn(List.of(gate(2, 0), gate(1, 0)));
        when(queue.dispatch(eq(1), anyLong(), anyInt(), any())).thenReturn(
                new LoginQueue.Dispatched(50, 0), new LoginQueue.Dispatched(48, 2), new LoginQueue.Dispatched(20, 0));
        dispatcher(1000, always()).tick();

        ArgumentCaptor<GateNodeInfo> picked = ArgumentCaptor.forClass(GateNodeInfo.class);
        verify(queue, times(3)).dispatch(eq(1), eq(1000L), eq(QueueDispatcher.CHUNK), picked.capture());
        assertThat(picked.getAllValues()).extracting(GateNodeInfo::getNodeId)
                .as("平局取节点号小的；第二段 gate1 已分 50；第三段 gate2 已分 48 < 50").containsExactly(1, 2, 2);
        assertThat(admits.get()).isEqualTo(118);
    }

    /** 同一客户端地址的陈旧条目（gate 重启前的旧节点号）不当放行目标，即使人数更少（批次 5.4 GatePicker 同地址去重）。 */
    @Test
    void 同一客户端地址只放给最新启动的条目() {
        when(queue.queueLength(1)).thenReturn(5L);
        GateNodeInfo stale = gate(1, 0).toBuilder().setStartedAtMs(1_000L).build();
        GateNodeInfo restarted = stale.toBuilder().setNodeId(3).setInstanceId("g3").setPlayerCount(4)
                .setStartedAtMs(2_000L).build();
        when(gates.listGates(1)).thenReturn(List.of(stale, restarted));
        when(queue.dispatch(eq(1), anyLong(), anyInt(), any())).thenReturn(new LoginQueue.Dispatched(5, 0));

        dispatcher(1000, always()).tick();

        verify(queue, times(1)).dispatch(1, 996, QueueDispatcher.CHUNK, restarted);
    }

    @Test
    void 没预算或没gate不放行() {
        when(queue.queueLength(1)).thenReturn(5L);
        when(gates.listGates(1)).thenReturn(List.of(gate(1, 10)));
        QueueDispatcher dispatcher = dispatcher(10, always());
        dispatcher.tick();
        when(gates.listGates(1)).thenReturn(List.of());
        dispatcher.tick();
        verify(queue, never()).dispatch(anyInt(), anyLong(), anyInt(), any());
    }

    @Test
    void 不是主什么都不碰_出错不抛_Error也接住() {
        AtomicBoolean lead = new AtomicBoolean(false);
        QueueDispatcher dispatcher = dispatcher(10, leaderWhen(lead::get));
        dispatcher.tick();
        verify(queue, never()).queueLength(anyInt());

        lead.set(true);
        when(queue.queueLength(1)).thenThrow(new IllegalStateException("Redis 不可达"));
        dispatcher.tick();
        assertThat(dispatcher.isLeader()).isTrue();
        verify(queue, never()).dispatch(anyInt(), anyLong(), anyInt(), any());

        QueueDispatcher broken = dispatcher(10, new QueueDispatcher.Leadership() {
            @Override
            public boolean holdOrAcquire() {
                throw new OutOfMemoryError("测试");
            }

            @Override
            public void release() {
            }
        });
        broken.tick();
        broken.tick();
    }

    /** 「没人放行」的告警读的就是这个数：锁查不到的那一轮要报不是，不能停在上一轮的「是」。 */
    @Test
    void 查锁出错的那一轮不算放行者_查得到了自己恢复() {
        AtomicBoolean reachable = new AtomicBoolean(true);
        QueueDispatcher dispatcher = dispatcher(10, leaderWhen(() -> {
            if (!reachable.get()) {
                throw new IllegalStateException("redis unreachable");
            }
            return true;
        }));
        dispatcher.tick();
        assertThat(dispatcher.isLeader()).isTrue();

        reachable.set(false);
        dispatcher.tick();
        assertThat(dispatcher.isLeader()).isFalse();

        reachable.set(true);
        dispatcher.tick();
        assertThat(dispatcher.isLeader()).isTrue();
        dispatcher.stop();
        assertThat(dispatcher.isLeader()).as("停服后让位").isFalse();
    }

    /** 取锁报错时锁可能已经写进去了：没当上主也照样放一次；放锁之后不再竞选，哪怕又轮到一拍。 */
    @Test
    void 停服时没当上主也放锁_之后不再竞选() {
        AtomicInteger acquires = new AtomicInteger();
        AtomicInteger releases = new AtomicInteger();
        QueueDispatcher dispatcher = dispatcher(10, new QueueDispatcher.Leadership() {
            @Override
            public boolean holdOrAcquire() {
                acquires.incrementAndGet();
                throw new IllegalStateException("加锁没收到应答");
            }

            @Override
            public void release() {
                releases.incrementAndGet();
            }
        });
        dispatcher.tick();
        assertThat(dispatcher.isLeader()).isFalse();

        dispatcher.stop();
        assertThat(releases.get()).isEqualTo(1);
        dispatcher.tick();
        assertThat(acquires.get()).as("停服之后的一拍不再取锁").isEqualTo(1);
    }

    @Test
    void 停服开始后在途的一轮放完手上这一段就收手() {
        when(queue.queueLength(1)).thenReturn(500L);
        when(gates.listGates(1)).thenReturn(List.of(gate(1, 0)));
        QueueDispatcher dispatcher = dispatcher(10_000, always());
        when(queue.dispatch(eq(1), anyLong(), anyInt(), any())).thenAnswer(inv -> {
            dispatcher.quiesce();
            return new LoginQueue.Dispatched(QueueDispatcher.CHUNK, 0);
        });

        dispatcher.tick();

        verify(queue, times(1)).dispatch(eq(1), anyLong(), anyInt(), any());
        assertThat(admits.get()).as("手上这一段照常计数").isEqualTo(QueueDispatcher.CHUNK);
    }

    @Test
    void 单区单拍受每拍放行上限封顶() {
        when(queue.queueLength(1)).thenReturn(500L);
        when(gates.listGates(1)).thenReturn(List.of(gate(1, 0)));
        when(queue.dispatch(eq(1), anyLong(), anyInt(), any())).thenAnswer(inv -> {
            int max = inv.getArgument(2);
            return new LoginQueue.Dispatched(max, 0);
        });
        QueueDispatcher capped = new QueueDispatcher(queue, new QueueCapacity(1.5), zones(10_000), gates,
                always(), admits::addAndGet, null, 75);

        capped.tick();

        assertThat(admits.get()).as("单拍上限 75 = 50 + 25，不再继续弹出").isEqualTo(75);
        verify(queue, times(1)).dispatch(1, 10_000L, 50, gate(1, 0));
        verify(queue, times(1)).dispatch(1, 10_000L, 25, gate(1, 0));
    }
}
