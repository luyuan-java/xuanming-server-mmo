package com.game.scene.season;

import com.game.proto.WuxingTowerLeaderboardEntry;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 五行幻境双周榜：本人流派与公平配装各一份（对齐 C++ {@code player_season.cpp} 的周榜段）。
 *
 * <p>全部方法只在场景逻辑线程上调。全服那份在 {@link Store} 里异步读写，本进程留一份 15 秒的读穿缓存：
 * 取榜立即返回手头这份，到期时在后台刷新。同一周内成绩只升不降。
 */
public final class WuxingRealmLeaderboard {

    static final int SHOWN = 20;
    static final long REFRESH_INTERVAL_MS = 15_000L;
    private static final int UNKNOWN_ROUNDS = 999_999;

    private static final Logger log = LoggerFactory.getLogger(WuxingRealmLeaderboard.class);
    private static final Comparator<WuxingTowerLeaderboardEntry> BEST_FIRST = Comparator
            .comparingLong(WuxingRealmLeaderboard::score).reversed()
            .thenComparing(WuxingTowerLeaderboardEntry::getPlayerId, Long::compareUnsigned);

    /** 全服共享的一份。 */
    public interface Store {

        /** 比已存的分数高才写。 */
        CompletionStage<?> write(int weekKey, long score, WuxingTowerLeaderboardEntry entry);

        CompletionStage<List<WuxingTowerLeaderboardEntry>> read(int weekKey, boolean freePreset, int limit);
    }

    private static final class Board {
        private int weekKey;
        private int pulledWeekKey;
        private long pulledAtMs;
        private List<WuxingTowerLeaderboardEntry> entries = List.of();
    }

    private final Store store;
    private final Executor logic;
    private final Board self = new Board();
    private final Board preset = new Board();
    private CompletionStage<?> lastWrite = CompletableFuture.completedFuture(null);

    /** 只有本进程这份（单测与没有 Redis 的本地运行）。 */
    public WuxingRealmLeaderboard() {
        this.store = null;
        this.logic = null;
    }

    public WuxingRealmLeaderboard(Store store, Executor logic) {
        this.store = Objects.requireNonNull(store, "store");
        this.logic = Objects.requireNonNull(logic, "logic");
    }

    /** 分数 = 最高关 × 10^6 − 回合数；没有回合数的排在同关最后。 */
    static long score(WuxingTowerLeaderboardEntry entry) {
        int rounds = entry.getBestRounds();
        return entry.getBestFloor() * 1_000_000L
                - (rounds <= 0 || rounds > UNKNOWN_ROUNDS ? UNKNOWN_ROUNDS : rounds);
    }

    /** 成绩比榜上的好才记；本进程立即可见，再异步写全服那份。 */
    public void record(int weekKey, WuxingTowerLeaderboardEntry entry) {
        if (entry.getPlayerId() == 0 || entry.getBestFloor() == 0) {
            return;
        }
        Board board = board(entry.getUseFreePreset());
        List<WuxingTowerLeaderboardEntry> updated = new ArrayList<>(SHOWN + 1);
        if (board.weekKey == weekKey) {
            for (WuxingTowerLeaderboardEntry existing : board.entries) {
                if (existing.getPlayerId() != entry.getPlayerId()) {
                    updated.add(existing);
                } else if (score(existing) >= score(entry)) {
                    return;
                }
            }
        }
        updated.add(entry);
        board.weekKey = weekKey;
        board.entries = shown(updated);
        if (store != null) {
            lastWrite = store.write(weekKey, score(entry), entry).exceptionally(e -> {
                log.warn("wuxing_realm_leaderboard_write_failed week_key={} preset={} player={}", weekKey, entry.getUseFreePreset(),
                        Long.toUnsignedString(entry.getPlayerId()), e);
                return null;
            });
        }
    }

    /** 本周前 20 名（带名次）。 */
    public List<WuxingTowerLeaderboardEntry> top(int weekKey, boolean freePreset, long nowMs) {
        Board board = board(freePreset);
        refreshIfDue(board, weekKey, freePreset, nowMs);
        if (board.weekKey != weekKey) {
            return List.of();
        }
        List<WuxingTowerLeaderboardEntry> ranked = new ArrayList<>(board.entries.size());
        for (WuxingTowerLeaderboardEntry entry : board.entries) {
            ranked.add(entry.toBuilder().setRank(ranked.size() + 1).build());
        }
        return ranked;
    }

    private void refreshIfDue(Board board, int weekKey, boolean freePreset, long nowMs) {
        long sincePull = nowMs - board.pulledAtMs;
        if (store == null || board.pulledWeekKey == weekKey && sincePull >= 0 && sincePull < REFRESH_INTERVAL_MS) {
            return;
        }
        board.pulledWeekKey = weekKey;
        board.pulledAtMs = nowMs;
        // 读排在自己最近一次写之后：否则刚上榜的人会被写入前的旧榜盖掉，直到下一次刷新
        lastWrite.thenCompose(ignored -> store.read(weekKey, freePreset, SHOWN)).whenCompleteAsync((entries, e) -> {
            if (e != null) {
                log.warn("wuxing_realm_leaderboard_read_failed week_key={} preset={}, serving the cached board",
                        weekKey, freePreset, e);
            } else if (Integer.compareUnsigned(board.weekKey, weekKey) <= 0) {
                board.weekKey = weekKey;
                board.entries = shown(new ArrayList<>(entries));
            }
        }, logic);
    }

    private static List<WuxingTowerLeaderboardEntry> shown(List<WuxingTowerLeaderboardEntry> entries) {
        entries.sort(BEST_FIRST);
        return entries.size() > SHOWN ? List.copyOf(entries.subList(0, SHOWN)) : entries;
    }

    private Board board(boolean freePreset) {
        return freePreset ? preset : self;
    }
}
