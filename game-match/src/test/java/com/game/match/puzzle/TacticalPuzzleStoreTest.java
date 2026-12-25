package com.game.match.puzzle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.game.common.deadline.Deadline;
import com.game.match.ranked.RankedTables;
import com.game.match.rating.RatingTestDatabase;
import com.game.match.support.PurgeBatch;
import com.game.table.ConfigTables;
import com.game.table.MatchErrorTip;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** 残局存储：删除分批，每个事务最多删一批闯关记录。 */
class TacticalPuzzleStoreTest {

    private static final RankedTables PRESETS = RankedTables.from(ConfigTables.load(Path.of("../config-data/tables")));
    private static final long AUTHOR = 7001L;
    private static final long PUZZLE = 88_001L;

    @Test
    void 热门残局分几个事务删完_没删完时先退回草稿() throws Exception {
        try (RatingTestDatabase db = RatingTestDatabase.h2()) {
            TacticalPuzzleStore store = new TacticalPuzzleStore(db.dataSource, () -> 1_730_000_000_000L, PRESETS);
            seedPuzzle(db, PUZZLE, AUTHOR, PurgeBatch.ROWS + 3);
            seedPuzzle(db, PUZZLE + 1, AUTHOR, 2);

            // 期限已过：第一批照删照提交，然后停在两批之间
            assertThrows(java.sql.SQLException.class, () -> store.deletePuzzle(AUTHOR, PUZZLE, Deadline.after(0)));
            assertEquals(3, clears(db, PUZZLE));
            assertEquals(TacticalPuzzleSpecValidator.STATE_DRAFT, number(db, "SELECT state FROM match_tactical_puzzle WHERE puzzle_id=?", PUZZLE));

            // 再点一次接着删完；别的残局不受影响
            store.deletePuzzle(AUTHOR, PUZZLE, Deadline.after(3_000));
            assertEquals(0, clears(db, PUZZLE));
            assertEquals(1, db.count("match_tactical_puzzle"));
            assertEquals(2, clears(db, PUZZLE + 1));

            assertEquals(MatchErrorTip.match_error.kMatchPuzzleNotOwner_VALUE, assertThrows(TacticalPuzzleStore.StoreException.class,
                    () -> store.deletePuzzle(9L, PUZZLE + 1, Deadline.after(3_000))).errorTip());
        }
    }

    private static long clears(RatingTestDatabase db, long puzzle) {
        return number(db, "SELECT COUNT(*) FROM match_tactical_puzzle_clear WHERE puzzle_id=?", puzzle);
    }

    private static long number(RatingTestDatabase db, String sql, long id) {
        return db.query(sql, rs -> {
            rs.next();
            return rs.getLong(1);
        }, id);
    }

    /** 一道已发布的残局，带 {@code clears} 条别人的闯关记录。 */
    private static void seedPuzzle(RatingTestDatabase db, long puzzle, long author, int clears) {
        db.update("INSERT INTO match_tactical_puzzle(puzzle_id,author_player_id,author_name,state,spec_revision,title,hint_text,tag_mask,"
                + "spec_payload,verified_battle_id,author_best_rounds,attempt_count,clear_count,global_best_rounds,like_count,"
                + "created_ms,published_ms,updated_ms) VALUES(?,?,'',?,1,'t','',0,?,0,0,?,0,0,0,1,1,1)",
                puzzle, author, TacticalPuzzleSpecValidator.STATE_PUBLISHED, new byte[0], clears);
        for (int i = 0; i < clears; i++) {
            db.update("INSERT INTO match_tactical_puzzle_clear(puzzle_id,player_id,attempts,cleared,best_rounds,liked,first_cleared_ms,updated_ms)"
                    + " VALUES(?,?,1,0,0,0,0,1)", puzzle, 1_000_000L + i);
        }
    }
}
