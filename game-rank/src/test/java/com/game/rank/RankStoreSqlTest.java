package com.game.rank;

import static com.game.proto.rank.RankSubmitMode.*;
import static com.game.rank.RankH2.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.proto.rank.*;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 写分、封榜、摘榜在真实 SQL 上的结果与互斥（设计见 docs/design/leaderboard.md）。 */
class RankStoreSqlTest {

    private final RankH2 db = new RankH2();

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    private static void refused(int tip, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(RankStore.Reject.class, reject -> assertThat(reject.tip).isEqualTo(tip));
    }

    /** 还在等别人的锁。 */
    private static void waiting(Future<?> call) {
        assertThatThrownBy(() -> call.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
    }

    private static void execute(Connection connection, String sql, Object... args) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
            statement.execute();
        }
    }

    @Test
    void 各片同时给同几个实体加分_一次都不丢() throws Exception {
        long board = db.open(false);
        int shards = 4, batches = 12;
        try (var threads = Executors.newFixedThreadPool(shards)) {
            var running = new ArrayList<Future<?>>();
            for (int shard = 0; shard < shards; shard++) {
                int number = shard;
                running.add(threads.submit(() -> {
                    for (int cursor = 1; cursor <= batches; cursor++)
                        db.submit(board, number, cursor, RANK_SUBMIT_INCREMENT, score(101 + cursor % 3, 1, cursor));
                    return null;
                }));
            }
            for (var one : running) one.get(60, TimeUnit.SECONDS);
        }
        assertThat(db.rows("SELECT COUNT(*),SUM(score) FROM rank_score WHERE board_id=?", board)).containsExactly("3,48");
        assertThat(db.rows("SELECT SUM(committed_cursor),SUM(entries) FROM rank_board_shard WHERE board_id=?", board)).containsExactly("48,3");
    }

    @Test
    void 新实体被别的片抢先插入_整笔重跑后按现值合并() throws Exception {
        long board = db.open(false);
        db.submit(board, 0, 1, RANK_SUBMIT_INCREMENT, score(999, 1, 1)); // 片行先建好，后面只剩分数行这一处争抢
        try (var other = db.source.getConnection(); var threads = Executors.newSingleThreadExecutor()) {
            other.setAutoCommit(false);
            execute(other, "INSERT INTO rank_score (board_id,generation,entity_id,score,order_key,achieved_ms,source_cursor,score_version) "
                    + "VALUES (?,?,101,100,?,5,1,0)", board, GENERATION, RankStore.orderKey(false, 100));
            var batch = threads.submit(() -> db.submit(board, 0, 2, RANK_SUBMIT_INCREMENT, score(101, 5, 9)));
            waiting(batch);
            other.commit();
            assertThat(batch.get(10, TimeUnit.SECONDS).getCommittedCursor()).isEqualTo(2);
        }
        assertThat(db.rows("SELECT score,order_key,achieved_ms FROM rank_score WHERE board_id=? AND entity_id=101", board))
                .containsExactly("105,-106,9");
        // 实体记在先插入的那一片名下，这一片不重复计
        assertThat(db.count("SELECT SUM(entries) FROM rank_board_shard WHERE board_id=?", board)).isEqualTo(1);
    }

    @Test
    void 榜行被占着时_已有片行的批次照样落账_新片要等() throws Exception {
        long board = db.open(false);
        db.submit(board, 0, 1, RANK_SUBMIT_SET, score(101, 10, 1));
        try (var other = db.source.getConnection(); var threads = Executors.newSingleThreadExecutor()) {
            other.setAutoCommit(false);
            execute(other, "SELECT board_id FROM rank_board WHERE board_id=? FOR UPDATE", board);
            assertThat(db.submit(board, 0, 2, RANK_SUBMIT_SET, score(102, 20, 2)).getCommittedCursor()).isEqualTo(2);
            var first = threads.submit(() -> db.submit(board, 1, 1, RANK_SUBMIT_SET, score(103, 30, 3)));
            waiting(first);
            other.rollback();
            assertThat(first.get(10, TimeUnit.SECONDS).getCommittedCursor()).isEqualTo(1);
        }
    }

    @Test
    void 每片的游标各自连续_重放回原结果_片号越界拒收() throws Exception {
        long board = db.open(false);
        db.submit(board, 3, 1, RANK_SUBMIT_SET, score(101, 10, 1));
        db.submit(board, RankStore.MAX_SOURCE_SHARDS - 1, 1, RANK_SUBMIT_SET, score(102, 20, 1));
        assertThat(db.submit(board, 3, 2, RANK_SUBMIT_SET, score(101, 11, 2)).getDuplicated()).isFalse();

        var replay = db.submit(board, 3, 1, RANK_SUBMIT_SET, score(101, 10, 1));
        assertThat(replay.getDuplicated()).isTrue();
        assertThat(replay.getCommittedCursor()).isEqualTo(2);
        refused(RankStore.CONFLICT, () -> db.submit(board, 3, 1, RANK_SUBMIT_SET, score(101, 999, 1)));
        refused(RankStore.CURSOR, () -> db.submit(board, 3, 4, RANK_SUBMIT_SET, score(101, 12, 3)));
        refused(RankStore.CURSOR, () -> db.submit(board, 5, 2, RANK_SUBMIT_SET, score(101, 12, 3)));
        refused(RankStore.INVALID, () -> db.submit(board, RankStore.MAX_SOURCE_SHARDS, 1, RANK_SUBMIT_SET, score(101, 12, 3)));
        refused(RankStore.INVALID, () -> db.submit(board, -1, 1, RANK_SUBMIT_SET, score(101, 12, 3)));
        assertThat(db.rows("SELECT source_shard,committed_cursor,entries FROM rank_board_shard WHERE board_id=? ORDER BY source_shard", board))
                .containsExactly("3,2,1", "1023,1,1");
    }

    @Test
    void 旧版本的分数迟到直接跳过_这一批照样落账() throws Exception {
        long board = db.open(false);
        db.submit(board, 0, 1, RANK_SUBMIT_SET, score(101, 100, 50, 5));
        db.submit(board, 1, 1, RANK_SUBMIT_SET, score(101, 90, 40, 4), score(102, 7, 40, 4));
        db.submit(board, 1, 2, RANK_SUBMIT_SET, score(101, 95, 60, 5));
        assertThat(db.rows("SELECT score,achieved_ms,score_version FROM rank_score WHERE board_id=? ORDER BY entity_id", board))
                .containsExactly("100,50,5", "7,40,4");
        // 新版本的分数更低也照写，达成时刻由生产者定
        db.submit(board, 1, 3, RANK_SUBMIT_SET, score(101, 80, 70, 6));
        assertThat(db.rows("SELECT score,achieved_ms,score_version FROM rank_score WHERE board_id=? AND entity_id=101", board))
                .containsExactly("80,70,6");
    }

    @Test
    void 三种写分方式_同分保留先达成的时刻_累加溢出整批不落() throws Exception {
        long board = db.open(false);
        db.submit(board, 0, 1, RANK_SUBMIT_SET_IF_HIGHER, score(101, 100, 10));
        db.submit(board, 0, 2, RANK_SUBMIT_SET_IF_HIGHER, score(101, 100, 20));
        db.submit(board, 0, 3, RANK_SUBMIT_SET_IF_HIGHER, score(101, 99, 30));
        db.submit(board, 0, 4, RANK_SUBMIT_SET, score(101, 100, 40));
        assertThat(db.rows("SELECT score,achieved_ms FROM rank_score WHERE board_id=?", board)).containsExactly("100,10");
        db.submit(board, 0, 5, RANK_SUBMIT_INCREMENT, score(101, Long.MAX_VALUE - 100, 50));
        refused(RankStore.INVALID, () -> db.submit(board, 0, 6, RANK_SUBMIT_INCREMENT, score(100, 1, 60), score(101, 1, 60)));
        assertThat(db.rows("SELECT entity_id,score,achieved_ms FROM rank_score WHERE board_id=?", board))
                .containsExactly("101," + Long.MAX_VALUE + ",50");
        assertThat(db.count("SELECT committed_cursor FROM rank_board_shard WHERE board_id=?", board)).isEqualTo(5);
    }

    @Test
    void 升序榜分数小的更好() throws Exception {
        long board = db.open(true);
        db.submit(board, 0, 1, RANK_SUBMIT_SET_IF_HIGHER, score(101, 100, 10), score(102, 60, 10));
        db.submit(board, 0, 2, RANK_SUBMIT_SET_IF_HIGHER, score(101, 50, 20), score(102, 61, 20));
        assertThat(db.rows("SELECT entity_id,score FROM rank_score WHERE board_id=? ORDER BY order_key", board)).containsExactly("101,50", "102,60");
    }

    @Test
    void 调用方与代次先于内容核对() throws Exception {
        long board = db.open(false);
        var batch = batch(board, 0, 1, RANK_SUBMIT_SET, score(101, 1, 1));
        refused(RankStore.NOT_FOUND, () -> db.store.submit("match", batch.toBuilder().setBoardId(board + 1).build(), budget()));
        refused(RankStore.INVALID, () -> db.store.submit("battle", batch, budget()));
        refused(RankStore.CONFLICT, () -> db.store.submit("match", batch.toBuilder().setGeneration(8).build(), budget()));
        refused(RankStore.CONFLICT, () -> db.store.submit("match", batch.toBuilder().setSourceEpoch(8).build(), budget()));
        refused(RankStore.INVALID, () -> db.store.freeze("battle", sealing(board, 1), budget()));
        assertThat(db.count("SELECT COUNT(*) FROM rank_board_shard")).isZero();
    }

    @Test
    void 封榜核对各片游标之和_写定名次与奖励过期时刻_之后只认重放() throws Exception {
        long board = db.open(false);
        db.submit(board, 0, 1, RANK_SUBMIT_SET, score(101, 30, 1), score(102, 20, 2));
        db.submit(board, 1, 1, RANK_SUBMIT_SET, score(103, 25, 3));
        refused(RankStore.CURSOR, () -> db.freeze(board, 3)); // 生产者发了 3 批，只落账 2 批
        refused(RankStore.CURSOR, () -> db.freeze(board, 1));
        assertThat(db.count("SELECT COUNT(*) FROM rank_settlement")).isZero();
        db.submit(board, 1, 2, RANK_SUBMIT_SET, score(103, 40, 4));

        long now = db.clock.get();
        var frozen = db.freeze(board, 3);
        assertThat(frozen.getWinnerCount()).isEqualTo(2);
        assertThat(db.rows("SELECT final_cursor,winner_count,sealed_ms FROM rank_settlement WHERE settlement_id=?", frozen.getSettlementId()))
                .containsExactly("3,2," + now);
        assertThat(db.rows("SELECT `rank`,entity_id,score FROM rank_snapshot ORDER BY `rank`")).containsExactly("1,103,40", "2,101,30");
        assertThat(db.rows("SELECT `rank`,player_id,status,next_attempt_ms,expire_ms FROM rank_mail_reward ORDER BY `rank`"))
                .containsExactly("1,103,1," + now + "," + (now + RankRewardPolicy.MAIL_WINDOW_MS),
                        "2,101,1," + now + "," + (now + RankRewardPolicy.MAIL_WINDOW_MS));

        var again = db.freeze(board, 3);
        assertThat(again.getDuplicated()).isTrue();
        assertThat(again.getSettlementId()).isEqualTo(frozen.getSettlementId());
        refused(RankStore.CONFLICT, () -> db.freeze(board, 2));
        refused(RankStore.CLOSED, () -> db.submit(board, 0, 2, RANK_SUBMIT_SET, score(101, 99, 9)));
        refused(RankStore.CLOSED, () -> db.submit(board, 2, 1, RANK_SUBMIT_SET, score(101, 99, 9)));
        assertThat(db.submit(board, 0, 1, RANK_SUBMIT_SET, score(101, 30, 1), score(102, 20, 2)).getDuplicated()).isTrue();
        assertThat(db.count("SELECT COUNT(*) FROM rank_mail_reward")).isEqualTo(2);
    }

    @Test
    void 封榜等在途的批次提交完再核游标() throws Exception {
        long board = db.open(false);
        db.submit(board, 0, 1, RANK_SUBMIT_SET, score(101, 30, 1));
        try (var other = db.source.getConnection(); var threads = Executors.newSingleThreadExecutor()) {
            other.setAutoCommit(false);
            execute(other, "UPDATE rank_board_shard SET committed_cursor=2 WHERE board_id=?", board); // 别的副本正在落第 2 批
            var sealing = threads.submit(() -> db.freeze(board, 2));
            waiting(sealing);
            other.commit();
            assertThat(sealing.get(10, TimeUnit.SECONDS).getWinnerCount()).isEqualTo(1);
        }
    }

    @Test
    void 摘掉的人之后的批次带不回来_计数减一_重放不再动账() throws Exception {
        long board = db.open(false);
        db.submit(board, 0, 1, RANK_SUBMIT_SET, score(101, 30, 1));
        db.submit(board, 1, 1, RANK_SUBMIT_SET, score(102, 20, 2), score(103, 10, 3));
        long removedAt = db.clock.get();
        assertThat(db.store.remove("admin", removal(board, 102, 1001), false, budget())).isFalse(); // 后台可以摘任意榜上的单个条目
        assertThat(db.count("SELECT SUM(entries) FROM rank_board_shard WHERE board_id=?", board)).isEqualTo(2);

        db.submit(board, 1, 2, RANK_SUBMIT_SET, score(102, 99, 9), score(104, 5, 9));
        assertThat(db.rows("SELECT entity_id FROM rank_score WHERE board_id=? ORDER BY entity_id", board)).containsExactly("101", "103", "104");
        assertThat(db.rows("SELECT committed_cursor,entries FROM rank_board_shard WHERE board_id=? AND source_shard=1", board))
                .containsExactly("2,3");

        assertThat(db.store.remove("admin", removal(board, 102, 1001), false, budget())).isTrue();
        refused(RankStore.CONFLICT, () -> db.store.remove("admin", removal(board, 103, 1001), false, budget()));
        db.clock.addAndGet(5_000);
        assertThat(db.store.remove("match", removal(board, 102, 1002), false, budget())).isFalse(); // 换个请求再摘一次：已经不在榜上
        assertThat(db.rows("SELECT entity_id,removed_ms FROM rank_removed_entry WHERE board_id=?", board)).containsExactly("102," + removedAt);
        assertThat(db.count("SELECT SUM(entries) FROM rank_board_shard WHERE board_id=?", board)).isEqualTo(3);
    }

    @Test
    void 计数与分数行对不上时整笔回滚() throws Exception {
        long board = db.open(false);
        db.submit(board, 0, 1, RANK_SUBMIT_SET, score(101, 30, 1));
        db.update("UPDATE rank_board_shard SET entries=0 WHERE board_id=?", board);
        assertThatThrownBy(() -> db.store.remove("match", removal(board, 101, 1001), false, budget())).isInstanceOf(SQLException.class);
        assertThat(db.rows("SELECT (SELECT COUNT(*) FROM rank_score),(SELECT COUNT(*) FROM rank_removed_entry),(SELECT COUNT(*) FROM rank_mutation)"))
                .containsExactly("1,0,0");
    }

    @Test
    void 整代只有开榜方能隐藏_封榜或隐藏之后不能再摘() throws Exception {
        long board = db.open(false);
        db.submit(board, 0, 1, RANK_SUBMIT_SET, score(101, 30, 1));
        refused(RankStore.INVALID, () -> db.store.remove("admin", removal(board, 0, 1001), true, budget()));
        refused(RankStore.INVALID, () -> db.store.remove("guild", removal(board, 101, 1001), false, budget()));
        refused(RankStore.INVALID, () -> db.store.remove("match", removal(board, 0, 1001), false, budget()));
        db.freeze(board, 1);
        refused(RankStore.CLOSED, () -> db.store.remove("match", removal(board, 101, 1001), false, budget()));

        assertThat(db.store.remove("match", removal(board, 0, 1002), true, budget())).isFalse();
        refused(RankStore.CLOSED, () -> db.store.remove("admin", removal(board, 101, 1003), false, budget()));
        refused(RankStore.CONFLICT, () -> db.submit(board, 0, 2, RANK_SUBMIT_SET, score(101, 1, 1)));
        refused(RankStore.NOT_FOUND, () -> db.store.page(101, GetRankPageRequest.newBuilder().setBoard(key()).build(), budget()));
        assertThat(db.count("SELECT COUNT(*) FROM rank_mail_reward")).isEqualTo(1); // 已经定下的奖励照发
    }
}
