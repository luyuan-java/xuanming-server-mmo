package com.game.guild;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.game.common.workshard.LoopLiveness;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import org.junit.jupiter.api.Test;

/** 周期收尾的两条约定：一步失败不挡后面的；上一轮没跑完或工作池满就跳过，不叠着跑。 */
class GuildSweeperTest {

    private final List<String> ran = new ArrayList<>();
    private final Queue<Runnable> queued = new ArrayDeque<>();
    private boolean poolFull;
    private final GuildSweeper sweeper = new GuildSweeper(steps(), task -> {
        if (poolFull) {
            throw new RejectedExecutionException("full");
        }
        queued.add(task);
    }, new LoopLiveness("guild", "test"), timer(), Duration.ofSeconds(10));

    private Map<String, GuildSweeper.Step> steps() {
        Map<String, GuildSweeper.Step> steps = new LinkedHashMap<>();
        steps.put("broken", () -> {
            ran.add("broken");
            throw new SQLException("db down");
        });
        steps.put("next", () -> ran.add("next"));
        return steps;
    }

    private static ScheduledExecutorService timer() {
        ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
        ScheduledFuture<?> schedule = mock(ScheduledFuture.class);
        when(timer.scheduleWithFixedDelay(any(), anyLong(), anyLong(), any())).thenAnswer(call -> schedule);
        return timer;
    }

    @Test
    void 一步失败后面的照跑_下一轮再来() {
        sweeper.submit();
        queued.remove().run();
        assertThat(ran).containsExactly("broken", "next");

        sweeper.submit();
        queued.remove().run();
        assertThat(ran).hasSize(4);
    }

    @Test
    void 上一轮没跑完不再投_工作池满了跳过这一轮() {
        poolFull = true;
        sweeper.submit();
        poolFull = false;
        sweeper.submit();
        sweeper.submit();
        assertThat(queued).hasSize(1);
        queued.remove().run();
        sweeper.submit();
        assertThat(queued).hasSize(1);
    }
}
