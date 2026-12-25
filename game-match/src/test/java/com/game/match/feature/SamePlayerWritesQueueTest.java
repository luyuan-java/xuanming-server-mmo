package com.game.match.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.game.common.player.PlayerRouteAuthority;
import com.game.match.puzzle.TacticalPuzzleSpecValidator;
import com.game.match.puzzle.TacticalPuzzleStore;
import com.game.match.ranked.RankedStore;
import com.game.match.ranked.RankedTables;
import com.game.match.rating.RatingTestDatabase;
import com.game.match.script.BattleScriptStore;
import com.game.proto.TacticalPuzzleEnemySpec;
import com.game.proto.TacticalPuzzleSpec;
import com.game.proto.eBattleScriptOrigin;
import com.game.proto.match.RankedCosmeticLoadout;
import com.game.table.ConfigTables;
import com.game.table.MatchErrorTip;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

/**
 * 「先数后插」与「读整行再写回」的几处：同一名玩家的两笔要在他的角色行上排队，后一笔看得见前一笔。
 * 读已提交下 {@code FOR UPDATE} 锁不住还不存在的行，不排队的话两笔并发会一起越过上限，或者后写的盖掉先写的。
 */
class SamePlayerWritesQueueTest {

    private static final RankedTables PRESETS = RankedTables.from(ConfigTables.load(Path.of("../config-data/tables")));
    private static final long PLAYER = 5_001L;
    private static final long NOW = 1_800_000_000_000L;

    @Test
    void 提交剧本_排在后面的看得见刚提交的那一条_到上限就拒() throws Exception {
        try (RatingTestDatabase db = withPlayer()) {
            BattleScriptStore store = new BattleScriptStore(db.dataSource, () -> NOW);
            var second = afterAnother(db, () -> store.submitScript(PLAYER, 0L, 2L, 0, new byte[] {1}, 1),
                    "INSERT INTO match_battle_script(script_id,owner_player_id,revision,content,review_state,approved_revision,"
                            + "approved_content,reject_reason,submitted_ms,reviewed_ms) VALUES(1,?,1,?,1,0,?,'',1,0)",
                    PLAYER, new byte[] {1}, new byte[0]);
            assertEquals(BattleScriptStore.Status.LIMIT_REACHED, second.status());
            assertEquals(1, db.count("match_battle_script"));
        }
    }

    @Test
    void 选用剧本_排在后面的看得见刚占掉的那一格_满了就拒() throws Exception {
        try (RatingTestDatabase db = withPlayer()) {
            BattleScriptStore store = new BattleScriptStore(db.dataSource, () -> NOW);
            var second = afterAnother(db,
                    () -> store.setLoadout(PLAYER, 0, 0, eBattleScriptOrigin.BATTLE_SCRIPT_ORIGIN_OFFICIAL, 1, 0L, 1),
                    "INSERT INTO match_battle_script_loadout(player_id,match_mode,battle_config_id,origin,official_script_id,"
                            + "player_script_id,updated_ms) VALUES(?,1,7,1,1,0,1)",
                    PLAYER);
            assertEquals(BattleScriptStore.Status.LOADOUT_FULL, second.status());
            assertEquals(1, db.count("match_battle_script_loadout"));
        }
    }

    @Test
    void 新建残局_排在后面的看得见刚存下的那一题_到上限就拒() throws Exception {
        try (RatingTestDatabase db = withPlayer()) {
            String insert = "INSERT INTO match_tactical_puzzle(puzzle_id,author_player_id,author_name,state,spec_revision,title,hint_text,"
                    + "tag_mask,spec_payload,verified_battle_id,author_best_rounds,attempt_count,clear_count,global_best_rounds,like_count,"
                    + "created_ms,published_ms,updated_ms) VALUES(?,?,'',?,1,'t','',0,?,0,0,0,0,0,0,1,0,1)";
            for (long puzzle = 1; puzzle < TacticalPuzzleSpecValidator.MAX_PUZZLES_PER_PLAYER; puzzle++) {
                db.update(insert, puzzle, PLAYER, TacticalPuzzleSpecValidator.STATE_DRAFT, new byte[0]);
            }
            TacticalPuzzleStore store = new TacticalPuzzleStore(db.dataSource, () -> NOW, PRESETS);
            TacticalPuzzleSpec spec = TacticalPuzzleSpec.newBuilder().setRoundLimit(3).setCharacterPresetId(102)
                    .setPlayerInitialHpPct(65).setPlayerInitialMpPct(80)
                    .addEnemies(TacticalPuzzleEnemySpec.newBuilder().setMonsterTableId(311).setInitialHpPct(90))
                    .build();
            var refused = assertThrows(ExecutionException.class, () -> afterAnother(db,
                    () -> store.saveDraft(PLAYER, "作者", 0L, "两回合破盾反杀", "", 0, spec, 99L),
                    insert, 10L, PLAYER, TacticalPuzzleSpecValidator.STATE_DRAFT, new byte[0]));
            assertEquals(MatchErrorTip.match_error.kMatchPuzzleLimitReached_VALUE,
                    ((TacticalPuzzleStore.StoreException) refused.getCause()).errorTip());
            assertEquals(TacticalPuzzleSpecValidator.MAX_PUZZLES_PER_PLAYER, db.count("match_tactical_puzzle"));
        }
    }

    @Test
    void 论剑预设与饰品同在一行_两种写入都不会盖掉对方刚写的() throws Exception {
        String insert = "INSERT INTO match_ranked_player_prefs(player_id,character_preset_id,pet_preset_id,rule_version,equipped_talisman_code,"
                + "equipped_avatar_pattern_code,equipped_card_bg_code,equipped_title_code,hide_talisman,updated_ms) VALUES(?,102,202,1,'','','','s1_title',0,1)";
        try (RatingTestDatabase db = withPlayer()) {
            RankedStore store = new RankedStore(db.dataSource, PRESETS, () -> NOW);
            var saved = afterAnother(db, () -> store.savePreset(PLAYER, 101, 201, PRESETS.ruleVersion()), insert, PLAYER).row();
            assertEquals("s1_title", saved.getEquippedTitleCode());
            assertEquals(101, saved.getCharacterPresetId());
        }
        try (RatingTestDatabase db = withPlayer()) {
            RankedStore store = new RankedStore(db.dataSource, PRESETS, () -> NOW);
            var saved = afterAnother(db, () -> store.updateCosmetic(PLAYER, RankedCosmeticLoadout.getDefaultInstance()), insert, PLAYER).row();
            assertEquals(102, saved.getCharacterPresetId());
            assertEquals(202, saved.getPetPresetId());
            assertEquals("", saved.getEquippedTitleCode());
        }
    }

    private static RatingTestDatabase withPlayer() {
        RatingTestDatabase db = RatingTestDatabase.h2();
        db.update("INSERT INTO player (player_id) VALUES (?)", PLAYER);
        return db;
    }

    /** 另一笔持着这名玩家的角色行、写下 {@code sql} 才提交；{@code write} 要等到那时才往下走。 */
    private static <T> T afterAnother(RatingTestDatabase db, Callable<T> write, String sql, Object... args) throws Exception {
        try (var pool = Executors.newSingleThreadExecutor(); Connection another = db.dataSource.getConnection()) {
            another.setAutoCommit(false);
            PlayerRouteAuthority.lock(another, List.of(PLAYER), 3);
            Future<T> waiting = pool.submit(write);
            assertThrows(TimeoutException.class, () -> waiting.get(300, TimeUnit.MILLISECONDS), "the write did not wait for the player row");
            insert(another, sql, args);
            another.commit();
            return waiting.get(5, TimeUnit.SECONDS);
        }
    }

    private static void insert(Connection connection, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            ps.executeUpdate();
        }
    }
}
