package com.game.team.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.deadline.Deadline;
import com.game.common.zone.MergedZoneResolver;
import com.game.proto.team.CreateTeamRequest;
import com.game.proto.team.StartTeamMatchRequest;
import com.game.proto.team.TeamLaunchOriginal;
import com.game.team.rules.Op;
import com.game.team.rules.RuleConfig;
import com.game.team.rules.TeamRules;
import com.game.team.rules.TeamTips;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 不停服合服之后的组队（H2 上走真实的 SQL 权威）：1 号在 1 区，2 号在 2 区，2 区合进 1 区。 */
class TeamMergedZoneTest {

    private static final long TEAM = 100;
    private static final RuleConfig RULES = new RuleConfig(false, 0);
    private static final MergedZoneResolver MERGED = MergedZoneResolver.of(Map.of(2, 1));
    private static final MergedZoneResolver UNMERGED = MergedZoneResolver.of(Map.of());
    private static final Deadline BUDGET = Deadline.after(60_000);

    private TeamTestDb.TestDb db;
    private TeamStore store;
    private volatile MergedZoneResolver zones = MERGED;

    @BeforeEach
    void 两个区的玩家在合服期间组成一队() throws Exception {
        db = TeamTestDb.createDb(0);
        TeamTestDb.seedPlayers(db.raw(), 1, 2);
        try (Connection c = db.raw().getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE player SET zone_id=2 WHERE player_id=2");
        }
        store = TeamTestDb.createParty(new TeamStore(db.normal(), () -> zones), TEAM, RULES, 1, 2);
    }

    @Test
    void 名册记原始区_开战原件也记原始区() throws Exception {
        assertThat(TeamRules.findMember(store.read(1, TEAM, BUDGET).record(), 2).getZoneId()).isEqualTo(2);
        TeamStore start = starting();
        assertThat(lock(start).commit()).isNotNull();
        assertThat(TeamLaunchOriginal.parseFrom(start.launchOriginal(BUDGET)).getZonesMap()).isEqualTo(Map.of(1L, 1, 2L, 2));
    }

    @Test
    void 源区玩家自己建队_服务层预读给的是最终区_不被当成归属变化() throws Exception {
        TeamTestDb.seedPlayers(db.raw(), 3);
        try (Connection c = db.raw().getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE player SET zone_id=2 WHERE player_id=3");
        }
        var request = CreateTeamRequest.newBuilder().setRequestId(UUID.randomUUID().toString()).build();
        MutateResult created = store.forActor(TeamTestDb.actor(3), "CreateTeam", request)
                .mutate(Bind.create(3, TEAM + 1), Op.create(3, TEAM + 1, 1), SessionLoader.NONE, RULES, BUDGET);
        assertThat(created.outcome()).isEqualTo(Outcome.COMMITTED);
        assertThat(created.commit().decision().record().getZoneId()).isEqualTo(2);
    }

    @Test
    void 撤销合服后留下的跨区队伍不能开战_名册与开战锁都不动() {
        long version = store.read(1, TEAM, BUDGET).version();
        zones = UNMERGED;

        assertThat(lock(starting()).code()).isEqualTo(TeamTips.CROSS_ZONE_DENIED);
        assertThat(store.read(1, TEAM, BUDGET).version()).isEqualTo(version);
        assertThat(store.read(1, TEAM, BUDGET).record().getMatchLockToken()).isEmpty();
    }

    private TeamStore starting() {
        return store.forActor(TeamTestDb.actor(1), "StartTeamMatch", StartTeamMatchRequest.newBuilder()
                .setExpectedTeamId(TEAM).setBattleConfigId(10).setTargetTeamSize(5).setRequestId(UUID.randomUUID().toString()).build());
    }

    private static PinnedResult lock(TeamStore start) {
        Snapshot snap = start.read(1, TEAM, BUDGET);
        return start.commitMatchLock(snap, 1, UUID.randomUUID().toString(), List.of(1L, 2L), snap.nowMs() + 30_000,
                BUDGET, Map.of(1L, 1, 2L, 1), 30, RULES);
    }
}
