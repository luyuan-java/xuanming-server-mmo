package com.game.guild.activity;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.game.common.deadline.Deadline;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.guild.rules.GuildLimits;
import com.game.guild.store.GuildActivityStore;
import com.game.guild.store.GuildH2;
import java.sql.SQLException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 战报隔离表的真 SQL（H2）：同一位点只留一份，点名之后才拿得到，结成就删、没结成撤掉点名，过了保留期清掉。 */
class ResultQuarantineSqlTest {

    private static final long NOW = GuildH2.NOW;
    private static final String TOPIC = "game-battle-result-g1";

    private final GuildH2 db = new GuildH2();
    private final GuildActivityStore store = new GuildActivityStore(new AuthorityJdbc(db.source), null, () -> 1L);

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    private static Deadline budget() {
        return Deadline.after(20_000);
    }

    @Test
    void 点名重来的一整圈() throws SQLException {
        store.poison(TOPIC, 3, 42, new byte[] {7}, NOW, budget());
        store.poison(TOPIC, 3, 42, new byte[] {8}, NOW + 1, budget());
        store.poison(TOPIC, 3, 43, new byte[] {9}, NOW, budget());
        assertTrue(store.replayRequested(10, budget()).isEmpty(), "没点名的不动");

        db.update("UPDATE guild_activity_result_poison SET replay_requested_ms = ? WHERE offset_id = 42", NOW);
        var requested = store.replayRequested(10, budget());
        assertEquals(1, requested.size());
        var original = requested.getFirst();
        assertEquals(42, original.offset());
        assertArrayEquals(new byte[] {7}, original.payload(), "重复隔离不改第一份原件");

        store.finishReplay(original, false, budget());
        assertTrue(store.replayRequested(10, budget()).isEmpty());
        assertEquals(2, db.count("guild_activity_result_poison"));
        store.finishReplay(original, true, budget());
        assertEquals(43, db.number("SELECT offset_id FROM guild_activity_result_poison"));
    }

    @Test
    void 过了保留期才清() throws SQLException {
        store.poison(TOPIC, 0, 1, new byte[] {1}, NOW, budget());
        store.purgeQuarantined(NOW + GuildLimits.SETTLED_ROW_RETENTION_MS, 200, budget());
        assertEquals(1, db.count("guild_activity_result_poison"));
        store.purgeQuarantined(NOW + GuildLimits.SETTLED_ROW_RETENTION_MS + 1, 200, budget());
        assertEquals(0, db.count("guild_activity_result_poison"));
    }
}
