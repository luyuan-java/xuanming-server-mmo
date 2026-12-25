package com.game.match.tournament;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.game.common.workshard.LoopLiveness;
import com.game.match.tournament.TournamentStore.LaunchSpec;
import com.game.proto.match.TournamentMatchView;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** 赛事后台驱动的一拍：谁来跑、每一步互不连累、凑齐的当场开局。 */
class TournamentSeasonDriverTest {

    private static TournamentSeasonDriver driver(TournamentStore store, BooleanSupplier owner, Consumer<LaunchSpec> launcher) {
        return new TournamentSeasonDriver(store, () -> 1L, owner, launcher, new LoopLiveness("match", "tournament_driver"));
    }

    @Test
    void 归本副本才跑_到点切阶段_把两边都等着的单配上并开局() throws Exception {
        try (TournamentFixture f = new TournamentFixture()) {
            AtomicBoolean owner = new AtomicBoolean();
            TournamentSeasonDriver driver = driver(f.store, owner::get, f.service()::launch);
            f.register(101, 1);
            f.register(102, 11);
            f.now.set(f.season().getQualifierStartMs());
            driver.tick();
            assertThat(f.season().getStage()).isEqualTo(TournamentSql.REGISTRATION);
            owner.set(true);
            driver.tick();
            assertThat(f.season().getStage()).isEqualTo(TournamentSql.QUALIFIER);

            f.start(1, 0);
            f.busy.add(1L);
            assertThat(f.start(11, 0).getState().getNumber()).as("对面的人正忙，先等着").isEqualTo(TournamentSql.WAITING);
            f.busy.clear();
            f.now.addAndGet(TournamentLaunches.FRESH_ENTRY_MS);
            driver.tick();
            assertThat(f.store.loadOverview(1, false).getMyActiveMatch().getState().getNumber()).isEqualTo(TournamentSql.IN_BATTLE);
        }
    }

    @Test
    void 当前阶段的结束时刻_不归本副本推进也照报_别的副本切走就跟着变() throws Exception {
        try (TournamentFixture f = new TournamentFixture()) {
            TournamentSeasonDriver standby = driver(f.store, () -> false, spec -> { });
            standby.tick();
            assertThat(standby.stageEndEpochSeconds()).isEqualTo(f.season().getQualifierStartMs() / 1000);

            f.now.set(f.season().getQualifierStartMs());
            standby.tick();
            assertThat(standby.stageEndEpochSeconds()).as("到点没人切，停在过去").isEqualTo(f.now.get() / 1000);
            driver(f.store, () -> true, spec -> { }).tick();
            standby.tick();
            assertThat(standby.stageEndEpochSeconds()).isEqualTo(f.season().getKnockoutStartMs() / 1000);
        }
    }

    @Test
    void 一步出错只记日志_后面的照做_已经转就绪的照样开局() throws Exception {
        LaunchSpec nextGame = new LaunchSpec(TournamentMatchView.getDefaultInstance(), 1, 5, List.of(), List.of());
        LaunchSpec warmup = new LaunchSpec(TournamentMatchView.getDefaultInstance(), 2, 5, List.of(), List.of());
        TournamentStore store = mock(TournamentStore.class);
        doThrow(new SQLException("database is down")).when(store).advanceSeason(anyLong(), any());
        doThrow(new IllegalStateException("unexpected")).when(store).releaseStale();
        doAnswer(call -> {
            call.<List<LaunchSpec>>getArgument(0).add(nextGame);
            throw new SQLException("database went down halfway");
        }).when(store).takeDueIntermissions(any());
        doAnswer(call -> call.<List<LaunchSpec>>getArgument(2).add(warmup)).when(store).pair(eq(TournamentSql.PHASE_WARMUP), anyLong(), any());

        List<LaunchSpec> launched = new ArrayList<>();
        driver(store, () -> true, launched::add).tick();
        assertThat(launched).containsExactly(nextGame, warmup);
        verify(store).withdrawOffline();
    }

    @Test
    void 能停能再起() {
        TournamentSeasonDriver driver = driver(mock(TournamentStore.class), () -> false, spec -> { });
        driver.start();
        assertThat(driver.isRunning()).isTrue();
        driver.stop();
        assertThat(driver.isRunning()).isFalse();
        driver.start();
        assertThat(driver.isRunning()).isTrue();
        driver.close();
        assertThat(driver.isRunning()).isFalse();
    }
}
