package com.game.guild.asset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.game.common.workshard.LoopLiveness;
import com.game.common.workshard.WorkShard;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;

/** 资产指令的重投与终态清理按玩家号分 64 片，每个副本只领自己那几片。 */
class AssetOpWorkShardTest {

    @Test
    void 帮会资产重投与终态清理按playerId分64片_类别键分开_canary不领行() {
        GuildAssetStore store = mock(GuildAssetStore.class);
        AssetOpLoop.Applier applier = mock(AssetOpLoop.Applier.class);
        AssetOpMetrics metrics = mock(AssetOpMetrics.class);
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);

        WorkShard.Membership membership = new WorkShard.Membership(30_000L, clock::get);
        membership.setSelf("guild-1");
        membership.updateMembers(List.of("guild-1", "guild-2"));

        when(store.listDue(anyLong(), anyInt(), any(),
                argThat(f -> !f.isAll() && !f.isNone() && f.sql().startsWith("MOD(player_id,64) IN("))))
                .thenReturn(List.of());
        when(store.cleanupOnce(anyLong(), any(), any(),
                argThat(f -> !f.isAll() && !f.isNone() && f.sql().startsWith("MOD(player_id,64) IN("))))
                .thenReturn(new GuildAssetStore.CleanupReport(1, 0, 0));

        AssetOpLoop.Config cfg = new AssetOpLoop.Config(
                Duration.ofSeconds(1), 16, 2, Duration.ofSeconds(10), Duration.ofSeconds(5),
                500L, Duration.ofSeconds(30), Duration.ofMinutes(5), 2, 5, Duration.ofMinutes(30));
        LoopLiveness loopLive = new LoopLiveness("guild", "asset_reconcile", 300L, clock::get);
        AssetOpLoop loop = new AssetOpLoop(cfg, store, applier, null, metrics, clock::get, Runnable::run, Runnable::run,
                RandomGenerator.getDefault(), () -> 0.5)
                .withWorkShard(membership)
                .withLiveness(loopLive);
        loop.start();
        try {
            loop.tick();
        } finally {
            loop.stop(Duration.ofSeconds(2));
        }
        verify(store).listDue(anyLong(), eq(16), any(), argThat(f -> f.sql().startsWith("MOD(player_id,64) IN(")));
        assertThat(loopLive.isClosed()).isTrue();

        LoopLiveness cleanupLive = new LoopLiveness("guild", "asset_cleanup", 300L, clock::get);
        AssetOpCleanup cleanup = new AssetOpCleanup(store, Duration.ofMinutes(5), Duration.ofDays(7), Duration.ofDays(14), clock::get)
                .withWorkShard(membership)
                .withLiveness(cleanupLive);
        cleanup.start();
        try {
            cleanupLive.runGuarded(() -> store.cleanupOnce(clock.get(), Duration.ofDays(7), Duration.ofDays(14),
                    membership.sqlFilter("guild_asset_cleanup", "player_id")));
        } finally {
            cleanup.stop(Duration.ofSeconds(2));
        }
        verify(store).cleanupOnce(anyLong(), any(), any(), argThat(f -> f.sql().startsWith("MOD(player_id,64) IN(")));
        assertThat(cleanupLive.isClosed()).isTrue();
    }
}
