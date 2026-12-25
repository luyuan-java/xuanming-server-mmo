package com.game.guild.activity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.game.common.deadline.Deadline;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.guild.rules.GuildTips;
import com.game.guild.store.GuildActivityStore;
import com.game.guild.store.GuildActivityStore.Participated;
import com.game.guild.store.GuildActivityStore.Rejected;
import com.game.guild.store.GuildH2;
import com.game.table.ConfigTables;
import com.game.table.GuildActivityTable;
import com.game.table.GuildRuleTable;
import com.game.table.RewardTable;
import com.game.table.Rewardreward;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 点灯、团圆入账的真 SQL（H2）：第几个人达标、资金一期只发一次、没凑齐整笔回滚。每日次数到顶要真库才能证明，见 {@code GuildActivityStoreTiDbTest}。 */
class GuildActivityParticipateSqlTest {

    private static final long NOW = GuildH2.NOW;
    private static final long GUILD = 11;
    private static final int LANTERN = 101;
    private static final int REUNION = 102;

    private final GuildH2 db = new GuildH2();
    private final GuildActivityStore store = new GuildActivityStore(new AuthorityJdbc(db.source), tables(), new AtomicLong(10_000)::incrementAndGet);

    @BeforeEach
    void fourMembersOfOneGuild() {
        db.guild(GUILD, 1, 1);
        for (long player = 2; player <= 5; player++) {
            db.member(GUILD, player, 0, 0, NOW - 86_400_000L);
        }
    }

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    private static Deadline budget() {
        return Deadline.after(20_000);
    }

    private static ConfigTables tables() {
        ConfigTables tables = mock(ConfigTables.class, RETURNS_DEEP_STUBS);
        when(tables.guildRule().find(1)).thenReturn(Optional.of(GuildRuleTable.newBuilder().setId(1).setActivityJoinMinHours(2)
                .setReunionMinOnlineMembers(3).build()));
        when(tables.guildActivity().all()).thenReturn(List.of(activity(LANTERN, ActivityRules.TYPE_LANTERN), activity(REUNION, ActivityRules.TYPE_REUNION)));
        when(tables.reward().find(1)).thenReturn(Optional.of(RewardTable.newBuilder().setId(1)
                .addReward(Rewardreward.newBuilder().setRewardItem(9).setRewardCount(2)).build()));
        return tables;
    }

    private static GuildActivityTable activity(int id, int type) {
        return GuildActivityTable.newBuilder().setId(id).setType(type).setEnabled(true).setMinGuildLevel(1).setPersonalContribution(10)
                .setGuildFunds(50).setGuildThreshold(3).setRewardId(1).setDailyLimit(1).build();
    }

    private long funds() {
        return db.number("SELECT funds FROM guild WHERE guild_id = ?", GUILD);
    }

    @Test
    void 第三个人点亮才达标_资金只发一次() throws SQLException {
        for (long player = 2; player <= 5; player++) {
            Participated lit = store.participate(player, GUILD, ActivityRules.TYPE_LANTERN, LANTERN, 0, NOW, budget());
            assertEquals(player == 4, lit.reachedNow(), "player " + player);
            assertEquals(player == 4, lit.fundsGranted(), "player " + player);
            assertEquals(player - 1, lit.view().getProgress());
            assertEquals(player >= 4, lit.view().getThresholdReached(), "player " + player);
            assertEquals(player >= 4 ? 50 : 0, funds());
        }
        assertEquals(4, db.count("guild_activity_reward_owed"));
    }

    @Test
    void 团圆没凑齐整笔回滚_凑齐过就不用再凑() throws SQLException {
        Rejected few = assertThrows(Rejected.class, () -> store.participate(2, GUILD, ActivityRules.TYPE_REUNION, REUNION, 2, NOW, budget()));
        assertEquals(GuildTips.ACTIVITY_THRESHOLD_NOT_REACHED, few.tip);
        assertEquals(List.of("2", "3"), few.parameters);
        for (String table : List.of("guild_daily_counter", "guild_activity_progress", "guild_activity_reward_owed")) {
            assertEquals(0, db.count(table), table);
        }
        assertEquals(0, db.number("SELECT contribution_balance FROM guild_member WHERE player_id = 2"));

        Participated first = store.participate(2, GUILD, ActivityRules.TYPE_REUNION, REUNION, 3, NOW, budget());
        assertTrue(first.reachedNow() && first.fundsGranted());
        Participated later = store.participate(3, GUILD, ActivityRules.TYPE_REUNION, REUNION, 0, NOW, budget());
        assertFalse(later.reachedNow() || later.fundsGranted());
        assertEquals(50, funds());
        assertEquals(10, db.number("SELECT contribution_balance FROM guild_member WHERE player_id = 3"));
    }
}
