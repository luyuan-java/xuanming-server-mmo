package com.game.data.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.data.testing.DataSqlFixture;
import java.time.Clock;
import org.junit.jupiter.api.Test;

/** 摘孤儿角色：有存档的、有人持有的、名下还有没结案业务的都拒绝；只剩归属行的才删，同时记进待清名单。 */
class OrphanPlayerDetacherSqlTest {

    @Test
    void 有存档_有人持有_有没结案业务都拒绝_只剩归属行才删_并记进待清名单() throws Exception {
        try (DataSqlFixture db = DataSqlFixture.create()) {
            OrphanPlayerDetacher detacher = new OrphanPlayerDetacher(db.playerStore(System::currentTimeMillis), db.playerMapper,
                    db.tx(), Clock.systemUTC());
            db.insertPlayer(8, 1, 1, 0, 5, true, 0, 1, 1);
            db.insertPlayer(9, 1, 1, 0, 5, false, System.currentTimeMillis() + 60_000, 1, 1);
            db.insertPlayer(10, 1, 1, 0, 5, true, 0, 1, 1);
            db.insertPlayer(11, 1, 1, 0, 5, true, 0, 1, 1);
            db.jdbc().update("DELETE FROM player_state WHERE player_id IN (9, 10, 11)");
            db.jdbc().update("UPDATE player SET trade_listing_id = 77 WHERE player_id = 10");
            db.jdbc().update("INSERT INTO guild_asset_op (op_id, player_id, status) VALUES (501, 11, 1)");

            for (long player : new long[] {8, 9, 10, 11}) {
                assertThatThrownBy(() -> detacher.detach(player, "ops", "test")).as("player %d", player)
                        .isInstanceOfSatisfying(OpsException.class,
                                e -> assertThat(e.code()).isEqualTo(OpsException.PLAYER_NOT_ORPHAN));
            }
            assertThat(db.count("player")).isEqualTo(4);
            assertThat(db.count("account_role_removal")).isZero();

            db.jdbc().update("DELETE FROM player_state WHERE player_id = 8");
            assertThat(detacher.detach(8, "ops", "orphan-cleanup")).containsEntry("detached", true)
                    .containsEntry("deletedPlayerRows", 1);
            assertThat(db.count("player")).as("只删了 8").isEqualTo(3);
            assertThat(db.jdbc().queryForList("SELECT player_id FROM account_role_removal WHERE account = 'acc8'", Long.class))
                    .as("他在别处的数据照这份名单清").containsExactly(8L);
            assertThat(detacher.detach(8, "ops", "again")).as("重复调用无害").containsEntry("deletedPlayerRows", 0);
        }
    }
}
