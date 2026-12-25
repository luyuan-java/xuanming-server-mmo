package com.game.guild;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.game.discovery.zone.MergedZoneCache;
import com.game.guild.cache.GuildCacheInvalidator;
import com.game.guild.cache.InvalidationOp;
import com.game.guild.push.GuildPushes;
import com.game.guild.rank.GuildRanks;
import com.game.guild.rules.GuildLimits;
import com.game.guild.rules.GuildRoles;
import com.game.guild.store.GuildH2;
import com.game.guild.store.GuildStore;
import com.game.guild.store.GuildStoreException;
import com.game.guild.war.GuildWarStore;
import com.game.proto.SyncDomain;
import com.game.proto.guild.GuildChangeKind;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * 注销删角后的帮会收尾（基线 role_fence_purge_test.go）：角色行还在就一行不动；离帮单独一批先提交，他自己的行一次至多清一批；
 * 清不下去以异常完成。从提供方入口走到 H2 库，钩子用生产那份装配。
 */
class GuildRolePurgeTest {

    private static final long GUILD = 700;
    private static final long LEADER = 10;
    private static final long NOW = GuildH2.NOW;

    private final GuildH2 db = new GuildH2();
    private final GuildCacheInvalidator invalidator = mock(GuildCacheInvalidator.class);
    private final GuildRanks ranks = mock(GuildRanks.class);
    private final GuildPushes pushes = mock(GuildPushes.class);
    private final GuildStore store = new GuildConfiguration().guildStore(db.tx(), new GuildConfiguration.SchemaReady("h2"),
            mock(MergedZoneCache.class), new StaticListableBeanFactory(Map.of("guildWarStore", new GuildWarStore(db.source))).getBeanProvider(GuildWarStore.class));
    private final GuildInternalServiceProvider provider =
            new GuildInternalServiceProvider(null, store, invalidator, ranks, pushes, Runnable::run, 5_000);

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    private void roleRemoved(long playerId) {
        db.update("DELETE FROM player WHERE player_id = ?", playerId);
    }

    private long rowsOf(String table, long playerId) {
        return db.number("SELECT COUNT(*) FROM " + table + " WHERE player_id = ?", playerId);
    }

    @Test
    void 角色行还在就以异常完成_一行不动() {
        db.guild(GUILD, 3, LEADER);
        assertThatThrownBy(() -> provider.purgeRemovedRole(LEADER).join()).hasRootCauseInstanceOf(GuildStoreException.class);
        assertThat(db.count("guild")).isEqualTo(1);
        assertThat(db.count("guild_member")).isEqualTo(1);
        assertThat(rowsOf("guild_player_state", LEADER)).isEqualTo(1);
        assertThatThrownBy(() -> provider.purgeRemovedRole(0).join()).as("0 号是全局插入守卫，不是角色")
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
        assertThat(rowsOf("guild_player_state", 0)).isEqualTo(1);
        verifyNoInteractions(invalidator, ranks, pushes);
    }

    @Test
    void 普通成员先离帮提交_他自己的行一次至多清一批_清完再调什么都不做() {
        long gone = 20;
        db.guild(GUILD, 3, LEADER);
        db.member(GUILD, gone, GuildRoles.MEMBER, 0, NOW);
        roleRemoved(gone);
        db.update("INSERT INTO guild_application(guild_id, player_id, apply_ms, expire_ms) VALUES (701, ?, 1, 2)", gone);
        db.update("INSERT INTO guild_war_garrison(guild_id, slot_index, player_id) VALUES (?, 1, ?)", GUILD, gone);
        db.update("INSERT INTO guild_player_op_seq(player_id, stream, next_seq, epoch) VALUES (?, 1, 5, 1)", gone);
        db.update("INSERT INTO guild_daily_counter(player_id, counter_kind, ref_id, period_key) VALUES (?, 1, 1, 20261225)", gone);
        db.update("INSERT INTO guild_client_request(player_id, client_request_id, op_id, created_ms) SELECT CAST(? AS BIGINT), X, X, 1 FROM SYSTEM_RANGE(1, "
                + GuildLimits.ROLE_PURGE_BATCH_ROWS + ")", gone);
        db.update("INSERT INTO guild_war_player_state(player_id, zone_id) VALUES (?, 3)", gone);
        db.update("INSERT INTO guild_war_credit_owed(player_id, op_id) VALUES (?, 1)", gone);
        db.update("INSERT INTO guild_emblem_refund_owed(player_id, purchase_op_id) VALUES (?, 1)", gone);
        db.update("INSERT INTO guild_client_request(player_id, client_request_id, op_id, created_ms) VALUES (?, 1, 1, 1)", LEADER);

        assertThat(provider.purgeRemovedRole(gone).join()).as("离帮单独一批").isFalse();
        for (String table : List.of("guild_member", "guild_player_state", "guild_application", "guild_war_garrison")) {
            assertThat(rowsOf(table, gone)).as(table).isZero();
        }
        assertThat(rowsOf("guild_client_request", gone)).as("这一批锁着 guild 行，不捎上他自己的行").isEqualTo(GuildLimits.ROLE_PURGE_BATCH_ROWS);
        verify(invalidator).afterCommit(eq(InvalidationOp.ROLE_PURGE), eq(GUILD), any(), eq(gone));
        verify(pushes).bumpDigest(List.of(LEADER), SyncDomain.SYNC_DOMAIN_GUILD);
        verify(pushes).notify(GuildChangeKind.GUILD_CHANGE_KIND_MEMBER_LEFT, GUILD, gone, gone, List.of(LEADER));

        assertThat(provider.purgeRemovedRole(gone).join()).as("清满一批").isFalse();
        assertThat(rowsOf("guild_client_request", gone)).as("序号行与计数行也算在这一批里").isEqualTo(2);
        assertThat(provider.purgeRemovedRole(gone).join()).isTrue();
        for (String table : List.of("guild_player_op_seq", "guild_daily_counter", "guild_client_request", "guild_war_player_state",
                "guild_war_credit_owed", "guild_emblem_refund_owed")) {
            assertThat(rowsOf(table, gone)).as(table).isZero();
        }
        assertThat(provider.purgeRemovedRole(gone).join()).as("重复调用").isTrue();
        assertThat(rowsOf("guild_client_request", LEADER)).as("别人的行不动").isEqualTo(1);
        verifyNoMoreInteractions(invalidator, ranks, pushes);
    }

    @Test
    void 帮主让位给职位最高的人_同职位比帮贡再比入帮时间() {
        db.guild(GUILD, 3, LEADER);
        db.member(GUILD, 21, GuildRoles.MEMBER, 9_000, NOW - 9);
        db.member(GUILD, 22, GuildRoles.OFFICER, 100, NOW - 1);
        db.member(GUILD, 23, GuildRoles.OFFICER, 100, NOW - 2);
        roleRemoved(LEADER);

        assertThat(provider.purgeRemovedRole(LEADER).join()).isFalse();
        assertThat(db.number("SELECT leader_id FROM guild WHERE guild_id = ?", GUILD)).isEqualTo(23);
        assertThat(db.number("SELECT player_id FROM guild_member WHERE guild_id = ? AND role = ?", GUILD, GuildRoles.LEADER)).isEqualTo(23);
        assertThat(db.count("guild_member")).isEqualTo(3);
        verify(pushes).notify(GuildChangeKind.GUILD_CHANGE_KIND_LEADER_TRANSFERRED, GUILD, LEADER, 23, List.of(21L, 22L, 23L));
        assertThat(provider.purgeRemovedRole(LEADER).join()).isTrue();
        verifyNoInteractions(ranks);
    }

    @Test
    void 只剩帮主就解散_放掉灵脉并摘榜_正在打的约战判给对手_不推送() {
        db.guild(GUILD, 3, LEADER);
        roleRemoved(LEADER);
        db.update("INSERT INTO guild_application(guild_id, player_id, apply_ms, expire_ms) VALUES (?, 31, 1, 2)", GUILD);
        db.update("INSERT INTO guild_activity_progress(guild_id, activity_id, period_key) VALUES (?, 1, 202652)", GUILD);
        db.update("INSERT INTO guild_war_leyline(zone_id, leyline_id, owner_guild_id) VALUES (3, 1, ?)", GUILD);
        db.update("INSERT INTO guild_war_feud(feud_id, zone_id, issuer_guild_id, target_guild_id, status, ends_at_ms) VALUES (900, 3, 800, ?, 2, ?)",
                GUILD, Long.MAX_VALUE);

        assertThat(provider.purgeRemovedRole(LEADER).join()).isFalse();
        for (String table : List.of("guild", "guild_member", "guild_application", "guild_activity_progress")) {
            assertThat(db.count(table)).as(table).isZero();
        }
        assertThat(db.number("SELECT owner_guild_id FROM guild_war_leyline")).isZero();
        assertThat(db.number("SELECT winner_guild_id FROM guild_war_feud WHERE status = 3")).isEqualTo(800);
        verify(ranks).disbandTombstone(eq(GUILD), eq(3), anyLong(), any());
        verifyNoInteractions(pushes);
        assertThat(provider.purgeRemovedRole(LEADER).join()).isTrue();
    }

    @Test
    void 池满以异常完成_不能回false() {
        CompletableFuture<Boolean> refused = new GuildInternalServiceProvider(null, store, invalidator, ranks, pushes, task -> {
            throw new RejectedExecutionException("full");
        }, 5_000).purgeRemovedRole(LEADER);
        assertThat(refused).isCompletedExceptionally();
    }
}
