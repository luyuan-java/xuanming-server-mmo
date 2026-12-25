package com.game.team.store;

import static com.game.team.store.TeamTestDb.actor;
import static com.game.team.store.TeamTestDb.createDb;
import static com.game.team.store.TeamTestDb.createParty;
import static com.game.team.store.TeamTestDb.seedPlayers;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.deadline.Deadline;
import com.game.common.team.TeamPolicyAuthority;
import com.game.common.team.TeamPolicyContract;
import com.game.proto.match.MatchMode;
import com.game.proto.match.RankedSeasonState;
import com.game.proto.team.StartTeamMatchRequest;
import com.game.table.MatchErrorTip;
import com.game.team.TeamProperties;
import com.game.team.rules.RuleConfig;
import com.game.team.rules.TeamTips;
import com.game.team.store.TeamTestDb.TestDb;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/** 真人 PVP 整队开战在事务里的三道校验：5v5 拒 4 人队、计分组排评分差上限（与策略指纹）、论剑结算期间不收。 */
class TeamPvpLimitsTest {

    private static void setRating(JdbcDataSource ds, long pid, long ratingCenti) throws Exception {
        try (Connection c = ds.getConnection();
             var ps = c.prepareStatement("MERGE INTO match_rating(player_id,rating_centi,games,updated_at_ms) KEY(player_id) VALUES(?,?,1,1000)")) {
            ps.setLong(1, pid);
            ps.setLong(2, ratingCenti);
            ps.executeUpdate();
        }
    }

    private static long launchCount(JdbcDataSource ds) throws Exception {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             var rs = s.executeQuery("SELECT COUNT(*) FROM team_launch")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Test
    void 配置校验与策略指纹包含评分差上限_不同副本配置拒启() throws Exception {
        TeamProperties def = new TeamProperties(null, null, null, null, null, null, null, null, null, null, null);
        assertThat(def.pvpRatingGapMax()).isEqualTo(TeamPolicyContract.DEFAULT_PVP_RATING_GAP_MAX);
        TeamProperties unlimited = new TeamProperties(null, null, null, null, null, null, null, null, null, null, 0);
        assertThat(unlimited.pvpRatingGapMax()).isZero();
        assertThatThrownBy(() -> new TeamProperties(null, null, null, null, null, null, null, null, null, null, -1))
                .isInstanceOf(IllegalArgumentException.class);

        TestDb db = createDb(500);
        try (Connection c = db.raw().getConnection()) {
            TeamPolicyAuthority.Contract loaded = TeamPolicyAuthority.load(c, 3);
            assertThat(loaded.pvpRatingGapMax()).isEqualTo(500);
        }
        assertThatThrownBy(() -> TeamTables.ensurePolicy(db.raw(), false, 300))
                .isInstanceOf(java.sql.SQLException.class);
    }

    @Test
    void 事务内复核5v5拒4人队与评分差超限整笔回滚_边界与0不限放行() throws Exception {
        // 1. 缺省上限 500 分：4 人队打 5v5 在事务内被拒（4031）；评分差 501 分被拒（4032）；差 500 分放行
        RuleConfig cfg = new RuleConfig(false, 500);
        TestDb db = createDb(500);
        seedPlayers(db.raw(), 1L, 2L, 3L, 4L);
        TeamStore store = createParty(db.normal(), 100L, cfg, 1L, 2L, 3L, 4L);
        Deadline d = Deadline.after(5000);
        Map<Long, Integer> zones4 = Map.of(1L, 1, 2L, 1, 3L, 1, 4L, 1);

        var pvp5Req = StartTeamMatchRequest.newBuilder()
                .setExpectedTeamId(100L).setBattleConfigId(10)
                .setMatchMode(MatchMode.MATCH_MODE_PVP_TEAM).setTargetTeamSize(5)
                .setRequestId(UUID.randomUUID().toString()).build();
        var bound5 = store.forActor(actor(1L), "StartTeamMatch", pvp5Req);
        var snap = bound5.read(1L, 100L, d);
        PinnedResult rejected4in5 = bound5.commitMatchLock(snap, 1L, UUID.randomUUID().toString(),
                List.of(1L, 2L, 3L, 4L), snap.nowMs() + 30_000, d, zones4, 30, cfg);
        assertThat(rejected4in5.code()).isEqualTo(TeamTips.PVP_PARTY_SIZE_NOT_ALLOWED);
        assertThat(launchCount(db.raw())).isZero();

        // 4 人队打 4v4，但 1 号=200100(2001分)，2..4 号缺行按 150000(1500分) -> 差 501 分 > 500 -> 4032 整笔回滚
        setRating(db.raw(), 1L, 200_100L);
        var pvp4TooWide = StartTeamMatchRequest.newBuilder()
                .setExpectedTeamId(100L).setBattleConfigId(10)
                .setMatchMode(MatchMode.MATCH_MODE_PVP_TEAM).setTargetTeamSize(4)
                .setRequestId(UUID.randomUUID().toString()).build();
        var boundWide = store.forActor(actor(1L), "StartTeamMatch", pvp4TooWide);
        PinnedResult rejectedGap = boundWide.commitMatchLock(snap, 1L, UUID.randomUUID().toString(),
                List.of(1L, 2L, 3L, 4L), snap.nowMs() + 30_000, d, zones4, 30, cfg);
        assertThat(rejectedGap.code()).isEqualTo(TeamTips.RATING_GAP_TOO_LARGE);
        assertThat(launchCount(db.raw())).isZero();

        // 调整为恰好 500 分差（200000 - 150000 = 50000 <= 500*100）-> 4v4 放行落盘
        setRating(db.raw(), 1L, 200_000L);
        var pvp4Exact = StartTeamMatchRequest.newBuilder()
                .setExpectedTeamId(100L).setBattleConfigId(10)
                .setMatchMode(MatchMode.MATCH_MODE_PVP_TEAM).setTargetTeamSize(4)
                .setRequestId(UUID.randomUUID().toString()).build();
        var boundExact = store.forActor(actor(1L), "StartTeamMatch", pvp4Exact);
        PinnedResult okExact = boundExact.commitMatchLock(snap, 1L, UUID.randomUUID().toString(),
                List.of(1L, 2L, 3L, 4L), snap.nowMs() + 30_000, d, zones4, 30, cfg);
        assertThat(okExact.code()).isEqualTo(TeamTips.OK);
        assertThat(okExact.commit()).isNotNull();
        assertThat(launchCount(db.raw())).isEqualTo(1L);

        // 2. 上限设为 0（不限）：1000 分差也能开战
        RuleConfig unlimitedCfg = new RuleConfig(false, 0);
        TestDb dbUnlimited = createDb(0);
        seedPlayers(dbUnlimited.raw(), 11L, 12L);
        setRating(dbUnlimited.raw(), 11L, 250_000L);
        setRating(dbUnlimited.raw(), 12L, 150_000L);
        TeamStore storeUnlimited = createParty(dbUnlimited.normal(), 200L, unlimitedCfg, 11L, 12L);
        var reqUnlimited = StartTeamMatchRequest.newBuilder()
                .setExpectedTeamId(200L).setBattleConfigId(10)
                .setMatchMode(MatchMode.MATCH_MODE_PVP_TEAM).setTargetTeamSize(5)
                .setRequestId(UUID.randomUUID().toString()).build();
        var boundUnlimited = storeUnlimited.forActor(actor(11L), "StartTeamMatch", reqUnlimited);
        var snapUnlimited = boundUnlimited.read(11L, 200L, d);
        PinnedResult okUnlimited = boundUnlimited.commitMatchLock(snapUnlimited, 11L, UUID.randomUUID().toString(),
                List.of(11L, 12L), snapUnlimited.nowMs() + 30_000, d, Map.of(11L, 1, 12L, 1), 30, unlimitedCfg);
        assertThat(okUnlimited.code()).isEqualTo(TeamTips.OK);
        assertThat(launchCount(dbUnlimited.raw())).isEqualTo(1L);
    }

    private static PinnedResult launchPair(TeamStore store, RuleConfig cfg) {
        Deadline d = Deadline.after(5000);
        var bound = store.forActor(actor(1L), "StartTeamMatch", StartTeamMatchRequest.newBuilder()
                .setExpectedTeamId(100L).setBattleConfigId(10).setMatchMode(MatchMode.MATCH_MODE_PVP_TEAM)
                .setRequestId(UUID.randomUUID().toString()).build());
        var snap = bound.read(1L, 100L, d);
        return bound.commitMatchLock(snap, 1L, UUID.randomUUID().toString(), List.of(1L, 2L), snap.nowMs() + 30_000, d,
                Map.of(1L, 1, 2L, 1), 30, cfg);
    }

    /** 收了就会锁着队伍一直排到新赛季：看最新一季，结算中或已过截止都当场拒，开战锁不落。 */
    @Test
    void 论剑结算期间整队开战当场被拒_开着才收() throws Exception {
        TestDb db = createDb(0);
        seedPlayers(db.raw(), 1L, 2L);
        RuleConfig cfg = new RuleConfig(false, 0);
        TeamStore store = createParty(db.normal(), 100L, cfg, 1L, 2L);
        int settling = MatchErrorTip.match_error.kMatchRankedSeasonSettling_VALUE;
        db.update("INSERT INTO match_ranked_season(season_id,state,end_ms) VALUES(1,?,0)", RankedSeasonState.RANKED_SEASON_STATE_CLOSED_VALUE);

        db.update("INSERT INTO match_ranked_season(season_id,state,end_ms) VALUES(2,?,0)", RankedSeasonState.RANKED_SEASON_STATE_SETTLING_VALUE);
        assertThat(launchPair(store, cfg).code()).isEqualTo(settling);
        // 截止时刻一到就不收，不等换季把状态改成结算中
        db.update("UPDATE match_ranked_season SET state=?,end_ms=1 WHERE season_id=2", RankedSeasonState.RANKED_SEASON_STATE_ACTIVE_VALUE);
        assertThat(launchPair(store, cfg).code()).isEqualTo(settling);
        assertThat(launchCount(db.raw())).isZero();

        db.update("UPDATE match_ranked_season SET end_ms=? WHERE season_id=2", Long.MAX_VALUE);
        assertThat(launchPair(store, cfg).code()).isEqualTo(TeamTips.OK);
        assertThat(launchCount(db.raw())).isEqualTo(1L);
    }
}
