package com.game.team.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.deadline.Deadline;
import com.game.common.workshard.WorkShard;
import com.game.proto.team.StartTeamMatchRequest;
import com.game.proto.team.TeamChangeReason;
import com.game.team.rules.RuleConfig;
import com.game.team.store.TeamStore.IdleTeam;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 闲置队伍的到期、续期与解散（H2 上走真实的 SQL 权威）：一支两人队 100。 */
class TeamIdleDisbandTest {

    private static final long TEAM = 100;
    private static final RuleConfig RULES = new RuleConfig(false, 0);
    private static final Deadline BUDGET = Deadline.after(60_000);

    private TeamTestDb.TestDb db;
    private TeamStore store;

    @BeforeEach
    void 建一支两人队() throws Exception {
        db = TeamTestDb.createDb(0);
        TeamTestDb.seedPlayers(db.raw(), 1, 2);
        store = TeamTestDb.createParty(db.normal(), TEAM, RULES, 1, 2);
    }

    @Test
    void 刚提交过的队伍有24小时_不会被扫到() {
        assertThat(store.read(1, TEAM, BUDGET).recordTtlSeconds()).isBetween(86_300L, 86_400L);
        assertThat(expired()).isEmpty();
    }

    @Test
    void 到期即解散_成员全部离队_另一个副本再办一次不生效() throws Exception {
        idleSince(-1);
        long before = store.read(1, TEAM, BUDGET).version();
        IdleTeam idle = expired().getFirst();
        assertThat(idle.teamId()).isEqualTo(TEAM);

        CommitResult commit = store.expireIdle(idle, BUDGET);

        assertThat(commit.version()).isEqualTo(before + 1);
        assertThat(commit.decision().left()).containsExactly(1L, 2L);
        assertThat(commit.decision().disbanded()).isTrue();
        assertThat(commit.decision().reason()).isEqualTo(TeamChangeReason.TEAM_CHANGE_REASON_DISBANDED);
        assertThat(commit.decision().actor()).as("系统解散，没有操作者").isZero();
        assertThat(store.read(1, TEAM, BUDGET).record()).isNull();
        assertThat(store.readFree(2, BUDGET).playerTeamId()).isZero();
        assertThat(store.expireIdle(idle, BUDGET)).as("别的副本拿着同一页").isNull();
        assertThat(expired()).as("墓碑不再被扫到").isEmpty();
    }

    @Test
    void 读队伍时续期_扫描和解散之间续上的也不解散() throws Exception {
        idleSince(3_600);
        Snapshot almost = store.read(1, TEAM, BUDGET);
        assertThat(TeamStore.needsTouch(almost)).as("剩不到 12 小时").isTrue();
        assertThat(store.touch(almost, BUDGET)).isTrue();
        assertThat(store.read(1, TEAM, BUDGET).recordTtlSeconds()).isGreaterThan(86_000);

        idleSince(-1);
        IdleTeam idle = expired().getFirst();
        assertThat(store.touch(store.read(1, TEAM, BUDGET), BUDGET)).as("已到期的留给后台解散").isFalse();
        idleSince(60);
        assertThat(store.expireIdle(idle, BUDGET)).isNull();
        assertThat(store.read(1, TEAM, BUDGET).record()).isNotNull();
    }

    @Test
    void 正在开战的队伍不解散() throws Exception {
        var request = StartTeamMatchRequest.newBuilder().setExpectedTeamId(TEAM).setBattleConfigId(10).setTargetTeamSize(5)
                .setRequestId(UUID.randomUUID().toString()).build();
        var bound = store.forActor(TeamTestDb.actor(1), "StartTeamMatch", request);
        Snapshot snap = bound.read(1, TEAM, BUDGET);
        assertThat(bound.commitMatchLock(snap, 1, UUID.randomUUID().toString(), List.of(1L, 2L), snap.nowMs() + 30_000,
                BUDGET, Map.of(1L, 1, 2L, 1), 30, RULES).commit()).isNotNull();
        idleSince(-1);

        assertThat(store.expireIdle(expired().getFirst(), BUDGET)).isNull();
        assertThat(store.read(1, TEAM, BUDGET).record()).isNotNull();
    }

    @Test
    void 没有到期时刻的旧行先补24小时_不当成已到期() throws Exception {
        run("UPDATE team_authority SET idle_expires_ms=0");

        assertThat(store.expireIdle(expired().getFirst(), BUDGET)).isNull();
        assertThat(store.read(1, TEAM, BUDGET).recordTtlSeconds()).isGreaterThan(86_000);
        assertThat(expired()).isEmpty();
    }

    @Test
    void 按游标翻页_别的片不归本副本() throws Exception {
        TeamTestDb.seedPlayers(db.raw(), 3);
        TeamTestDb.createParty(db.normal(), TEAM + 1, RULES, 3);
        idleSince(-1);

        List<IdleTeam> first = store.idleTeams(IdleTeam.START, WorkShard.SqlFilter.ALL, 1, BUDGET);
        assertThat(first).extracting(IdleTeam::teamId).containsExactly(TEAM);
        assertThat(store.idleTeams(first.getFirst(), WorkShard.SqlFilter.ALL, 1, BUDGET)).extracting(IdleTeam::teamId).containsExactly(TEAM + 1);
        var onlyFirstTeam = WorkShard.sqlFilter(key -> key.equals("k:" + TEAM % WorkShard.SHARDS), "k", "team_id");
        assertThat(store.idleTeams(IdleTeam.START, onlyFirstTeam, 9, BUDGET)).extracting(IdleTeam::teamId).containsExactly(TEAM);
    }

    private List<IdleTeam> expired() {
        return store.idleTeams(IdleTeam.START, WorkShard.SqlFilter.ALL, 16, BUDGET);
    }

    /** 把全部队伍的到期时刻改成库时钟的 seconds 秒之后（负数 = 已经过了）。 */
    private void idleSince(long seconds) throws Exception {
        run("UPDATE team_authority SET idle_expires_ms=" + SqlTeamAuthority.NOW + "+(" + seconds * 1000 + ")");
    }

    private void run(String sql) throws Exception {
        try (Connection c = db.raw().getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate(sql);
        }
    }
}
