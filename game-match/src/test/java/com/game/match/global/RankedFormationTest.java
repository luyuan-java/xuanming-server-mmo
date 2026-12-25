package com.game.match.global;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.deadline.Deadline;
import com.game.match.MatchProperties;
import com.game.match.global.pb.GlobalFormationRow;
import com.game.match.global.pb.GlobalMember;
import com.game.match.global.pb.GlobalProbeProfile;
import com.game.match.global.pb.GlobalProfileRow;
import com.game.match.global.pb.GlobalTicketRow;
import com.game.match.ranked.RankedStore;
import com.game.match.ranked.RankedTables;
import com.game.match.support.MatchModes;
import com.game.match.support.MatchTxTest;
import com.game.pbmysql.PbMysql;
import com.game.proto.RankedMatchContext;
import com.game.proto.match.NetworkProbeGrant;
import com.game.proto.match.NetworkProbeReceipt;
import com.game.proto.match.RankedMatchRatingStatus;
import com.game.table.ConfigTables;
import com.google.protobuf.ByteString;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 论剑的局与换季之间的接线：成局事务里冻结赛季上下文并登记，没有结果的局销掉登记，旧季还排着的单由换季关掉。 */
class RankedFormationTest {

    private static final RankedTables TABLES = RankedTables.from(ConfigTables.load(Path.of("../config-data/tables")));

    private final PbMysql rows = GlobalMatchStore.registry();
    private VoidSettlementAndEarlyAbortTest.TestDb db;
    private RankedStore ranked;
    private GlobalMatchStore store;

    @BeforeEach
    void open() throws Exception {
        db = VoidSettlementAndEarlyAbortTest.createDb();
        ranked = new RankedStore(db.normal(), TABLES, System::currentTimeMillis);
        store = store(db.normal());
        ranked.ensureActiveSeason();
    }

    private GlobalMatchStore store(DataSource source) throws SQLException {
        return new GlobalMatchStore(source, new GlobalMatchProperties(true, false, 30, 180, 120, "test-global-probe-secret-0123456789"),
                new MatchProperties(null, null, null, null, null, null, null, null, null, null, null, null, null)).withRanked(ranked);
    }

    @Test
    void 成局冻结赛季上下文并登记_到截止就开不了() throws Exception {
        claim(9_301, 11, 12);
        RankedMatchContext season = RankedMatchContext.parseFrom(store.formation(9_301).getRankedContext());
        assertThat(season.getSeasonId()).isEqualTo(1);
        assertThat(season.getTeamSize()).isEqualTo(1);
        assertThat(numbers("SELECT battle_id FROM match_ranked_unsettled")).containsExactly(9_301L);

        sql("UPDATE match_ranked_season SET end_ms=1");
        assertThatThrownBy(() -> claim(9_302, 13, 14)).hasStackTraceContaining("the ranked season is not open");
        assertThat(store.ticket(13).getState()).as("整笔退回，人还是自由的").isEqualTo(4);
        assertThat(numbers("SELECT battle_id FROM match_ranked_unsettled")).containsExactly(9_301L);
    }

    /** 成局读赛季时还没停招、提交时已经停了：最后由成局闸挡下，换季不会漏等这一局。 */
    @Test
    void 读赛季之后才停招_成局闸挡下来() throws Exception {
        sql("INSERT INTO match_ranked_admission_gate(stripe_id,closed_season_id) VALUES(" + 9_303 % 256 + ",1)");
        assertThatThrownBy(() -> claim(9_303, 13, 14)).hasStackTraceContaining("the ranked season has stopped forming battles");
        assertThat(numbers("SELECT battle_id FROM match_global_formation")).isEmpty();
    }

    @Test
    void 成局撞上死锁_整笔重来只成一局_再撞一次才报错() throws Exception {
        for (int deadlocks = 1; deadlocks <= 2; deadlocks++) {
            AtomicInteger left = new AtomicInteger(deadlocks);
            GlobalMatchStore flaky = store(MatchTxTest.failing(db.normal(), sql -> {
                if (sql.startsWith("INSERT INTO `match_ranked_unsettled`") && left.getAndDecrement() > 0) {
                    throw new SQLException("Deadlock found when trying to get lock", "40001", 1213);
                }
            }));
            long battleId = 9_310 + deadlocks;
            long a = 30 + 2L * deadlocks;
            List<GlobalTicketRow> tickets = tickets(a, a + 1);
            if (deadlocks == 1) {
                claim(flaky, battleId, tickets);
            } else {
                assertThatThrownBy(() -> claim(flaky, battleId, tickets)).hasStackTraceContaining("Deadlock found");
            }
        }
        assertThat(numbers("SELECT battle_id FROM match_global_formation")).containsExactly(9_311L);
        assertThat(numbers("SELECT battle_id FROM match_ranked_unsettled")).containsExactly(9_311L);
        assertThat(store.ticket(34).getState()).isEqualTo(4);
    }

    @Test
    void 没有结果的局销掉登记_开打以后作废的给每人留一行战果() throws Exception {
        claim(9_304, 15, 16);
        VoidSettlementAndEarlyAbortTest.saveIntent(store, 9_304);
        assertThat(store.abortConfirmedDeadInstance(9_304)).isEqualTo(2);
        assertThat(ranked.getBattleResult(15, 9_304).orElseThrow().getStatus()).isEqualTo(RankedMatchRatingStatus.RANKED_MATCH_RATING_VOID);
        assertThat(ranked.getBattleResult(16, 9_304).orElseThrow().getPlayerTeamIndex()).isEqualTo(1);

        claim(9_305, 17, 18);
        store.finish(store.acquireWork(9_305), false);
        assertThat(ranked.getBattleResult(17, 9_305)).as("没开打就散了的不留").isEmpty();
        assertThat(numbers("SELECT battle_id FROM match_ranked_unsettled")).isEmpty();
    }

    @Test
    void 换季关掉截止以前入队的单_之后入队的不动() throws Exception {
        long end = store.now() - 1_000;
        queued(21, end - 1, MatchModes.PVP_TEAM);
        queued(22, end, MatchModes.PVP_TEAM);
        queued(23, end - 1, MatchModes.PVE_TEAM);
        assertThat(store.rankedQueuedBefore(end, Deadline.after(3_000))).isTrue();

        store.closeRankedQueuedBefore(end, Deadline.after(3_000));
        assertThat(store.rankedQueuedBefore(end, Deadline.after(3_000))).isFalse();
        assertThat(store.ticket(21).getState()).isEqualTo(4);
        assertThat(store.ticket(22).getState()).isEqualTo(1);
        assertThat(store.ticket(23).getState()).as("别的玩法不归换季管").isEqualTo(1);
    }

    // ================================================================ 夹具

    /** 排队成局要整队与路由的全套表，这里走点名开局那条：冻结与登记是同一段代码。 */
    private void claim(long battleId, long a, long b) throws Exception {
        claim(store, battleId, tickets(a, b));
    }

    private static void claim(GlobalMatchStore store, long battleId, List<GlobalTicketRow> tickets) {
        store.claim(tickets, GlobalFormationRow.newBuilder().setBattleId(battleId).setOperationId(UUID.randomUUID().toString())
                .setMode(MatchModes.PVP_TEAM).setConfigId(5).setRegion(1).setNodeId(1).setInstanceId("inst-A").setHost("127.0.0.1").setPort(21200)
                .addMembers(GlobalMember.newBuilder().setPlayerId(tickets.get(0).getPlayerId()).setTeamIndex(0))
                .addMembers(GlobalMember.newBuilder().setPlayerId(tickets.get(1).getPlayerId()).setTeamIndex(1)).build(), true);
    }

    private List<GlobalTicketRow> tickets(long a, long b) throws Exception {
        List<GlobalTicketRow> tickets = List.of(ticket(a, store.now(), MatchModes.PVP_TEAM).build(), ticket(b, store.now(), MatchModes.PVP_TEAM).build());
        try (Connection c = db.raw().getConnection()) {
            for (GlobalTicketRow row : tickets) {
                rows.insert(c, GlobalProfileRow.newBuilder().setPlayerId(row.getPlayerId()).setPayload(row.getProfile()).setExpiresMs(row.getExpiresMs()).build());
            }
        }
        return tickets;
    }

    /** 单排也是一个单位。 */
    private void queued(long player, long enqueuedMs, int mode) throws Exception {
        GlobalTicketRow.Builder row = ticket(player, enqueuedMs, mode).setState(1).setTicket(UUID.randomUUID().toString());
        row.setQueueUnitId(GlobalQueueUnits.soloId(row.build()));
        try (Connection c = db.raw().getConnection()) {
            c.setAutoCommit(false);
            rows.insert(c, row.build());
            new GlobalQueueUnits(rows, null).create(c, List.of(row.build()), ByteString.EMPTY);
            c.commit();
        }
    }

    private GlobalTicketRow.Builder ticket(long player, long enqueuedMs, int mode) throws Exception {
        sql("INSERT INTO player(player_id,account,owner_revision,trade_listing_id,zone_id) VALUES(" + player + ",'acc-" + player + "',1,0,1)");
        long now = store.now();
        var grant = NetworkProbeGrant.newBuilder().setPlanId("plan").setSessionBinding("binding").setPhysicalRegion(1).setExpiresAtMs(now + 60_000);
        ByteString profile = GlobalProbeProfile.newBuilder().setPlanId("plan").setSessionBinding("binding")
                .setOwnerAccount("acc-" + player).setOwnerRevision(1)
                .addReceiptPayloads(NetworkProbeReceipt.newBuilder().setGrant(grant).setSampleCount(3).setRttMs(20)
                        .setMeasuredAtMs(now - 1).setExpiresAtMs(now + 60_000).build().toByteString())
                .build().toByteString();
        return GlobalTicketRow.newBuilder().setPlayerId(player).setMode(mode).setConfigId(mode == MatchModes.PVP_TEAM ? 5 : 1).setTeamSize(2)
                .setZoneId(1).setPreferredRegion(1).setEnqueuedMs(enqueuedMs).setExpiresMs(now + 60_000)
                .setOwnerAccount("acc-" + player).setOwnerRevision(1).setProfile(profile);
    }

    private void sql(String statement) throws Exception {
        try (Connection c = db.raw().getConnection(); Statement s = c.createStatement()) {
            s.execute(statement);
        }
    }

    private List<Long> numbers(String query) throws Exception {
        try (Connection c = db.raw().getConnection(); Statement s = c.createStatement(); var row = s.executeQuery(query)) {
            List<Long> out = new ArrayList<>();
            while (row.next()) {
                out.add(row.getLong(1));
            }
            return out;
        }
    }
}
