package com.game.scene.season;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.proto.WuxingTowerLeaderboardEntry;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;

/** 双周榜的本进程缓存：成绩只升不降、两榜分开、换周清空、15 秒刷一次、读排在自己的写之后。 */
final class WuxingRealmLeaderboardTest {

    private static final int WEEK = 2971;

    private static final class ManualStore implements WuxingRealmLeaderboard.Store {
        final List<String> calls = new ArrayList<>();
        final Deque<CompletableFuture<Object>> writes = new ArrayDeque<>();
        final Deque<CompletableFuture<List<WuxingTowerLeaderboardEntry>>> reads = new ArrayDeque<>();

        @Override
        public CompletionStage<?> write(int weekKey, long score, WuxingTowerLeaderboardEntry entry) {
            calls.add("write " + weekKey + " " + score);
            writes.add(new CompletableFuture<>());
            return writes.getLast();
        }

        @Override
        public CompletionStage<List<WuxingTowerLeaderboardEntry>> read(int weekKey, boolean freePreset, int limit) {
            calls.add("read " + weekKey + " " + freePreset);
            reads.add(new CompletableFuture<>());
            return reads.getLast();
        }
    }

    private static WuxingTowerLeaderboardEntry entry(long playerId, int floor, int rounds, boolean preset) {
        return WuxingTowerLeaderboardEntry.newBuilder().setPlayerId(playerId).setBestFloor(floor).setBestRounds(rounds)
                .setUseFreePreset(preset).build();
    }

    private static List<Long> players(List<WuxingTowerLeaderboardEntry> entries) {
        return entries.stream().map(WuxingTowerLeaderboardEntry::getPlayerId).toList();
    }

    @Test
    void 关数高的在前_同关回合少的在前_没有回合数的垫底_差成绩不覆盖好成绩() {
        WuxingRealmLeaderboard board = new WuxingRealmLeaderboard();
        board.record(WEEK, entry(1, 6, 40, false));
        board.record(WEEK, entry(2, 6, 30, false));
        board.record(WEEK, entry(3, 6, 0, false));
        board.record(WEEK, entry(4, 5, 1, false));
        board.record(WEEK, entry(2, 6, 31, false));
        board.record(WEEK, entry(9, 6, 10, true));
        board.record(WEEK, entry(0, 6, 1, false));

        List<WuxingTowerLeaderboardEntry> top = board.top(WEEK, false, 0);
        assertThat(players(top)).containsExactly(2L, 1L, 3L, 4L);
        assertThat(top.get(0).getBestRounds()).isEqualTo(30);
        assertThat(top).extracting(WuxingTowerLeaderboardEntry::getRank).containsExactly(1, 2, 3, 4);
        assertThat(players(board.top(WEEK, true, 0))).as("公平榜单独一份").containsExactly(9L);
        assertThat(board.top(WEEK + 1, false, 0)).as("新的一周从空榜开始").isEmpty();
    }

    @Test
    void 只展示前20名() {
        WuxingRealmLeaderboard board = new WuxingRealmLeaderboard();
        for (int i = 1; i <= 25; i++) {
            board.record(WEEK, entry(i, 6, i, false));
        }
        assertThat(players(board.top(WEEK, false, 0))).hasSize(20).startsWith(1L).endsWith(20L);
    }

    @Test
    void 读等自己的写落地_15秒内不重复读_读失败沿用手头这份() {
        ManualStore store = new ManualStore();
        WuxingRealmLeaderboard board = new WuxingRealmLeaderboard(store, Runnable::run);
        board.record(WEEK, entry(1, 3, 12, false));
        assertThat(players(board.top(WEEK, false, 1_000))).containsExactly(1L);
        assertThat(store.calls).containsExactly("write 2971 2999988");

        store.writes.remove().complete(1L);
        assertThat(store.calls).endsWith("read 2971 false");
        store.reads.remove().complete(List.of(entry(1, 3, 12, false), entry(7, 6, 20, false)));
        assertThat(players(board.top(WEEK, false, 15_999))).containsExactly(7L, 1L);
        assertThat(store.calls).hasSize(2);

        board.top(WEEK, false, 16_000);
        store.reads.remove().completeExceptionally(new IllegalStateException("redis down"));
        assertThat(players(board.top(WEEK, false, 16_001))).containsExactly(7L, 1L);
    }

    @Test
    void 写失败不影响之后的读_上周的迟到应答不盖新的一周() {
        ManualStore store = new ManualStore();
        WuxingRealmLeaderboard board = new WuxingRealmLeaderboard(store, Runnable::run);
        board.top(WEEK, false, 1_000);
        board.record(WEEK + 1, entry(1, 2, 5, false));
        store.writes.remove().completeExceptionally(new IllegalStateException("redis down"));
        store.reads.remove().complete(List.of(entry(8, 6, 20, false)));
        assertThat(players(board.top(WEEK + 1, false, 2_000))).containsExactly(1L);
        assertThat(store.calls).endsWith("read 2972 false");
    }
}
