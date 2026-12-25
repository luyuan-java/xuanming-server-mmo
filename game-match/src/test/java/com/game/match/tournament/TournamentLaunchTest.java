package com.game.match.tournament;

import static com.game.match.tournament.TournamentFixture.name;
import static com.game.match.tournament.TournamentFixture.tip;
import static com.game.match.tournament.TournamentSql.FORFEIT;
import static com.game.match.tournament.TournamentSql.INTERMISSION;
import static com.game.match.tournament.TournamentSql.IN_BATTLE;
import static com.game.match.tournament.TournamentSql.KNOCKOUT;
import static com.game.match.tournament.TournamentSql.PHASE_KNOCKOUT;
import static com.game.match.tournament.TournamentSql.PHASE_QUALIFIER;
import static com.game.match.tournament.TournamentSql.PHASE_WARMUP;
import static com.game.match.tournament.TournamentSql.QUALIFIER;
import static com.game.match.tournament.TournamentSql.READY;
import static com.game.match.tournament.TournamentSql.REGISTRATION;
import static com.game.match.tournament.TournamentSql.WAITING;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentLineupInvalid_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentMatchNotReady_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentMemberNotEnough_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentNotCaptain_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentQualifierLimit_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentStageClosed_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentWarmupUnavailable_VALUE;
import static com.game.table.TeamErrorTip.team_error.kTeamMemberNotReady_VALUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.id.Snowflake;
import com.game.match.feature.pb.MatchTournamentMatchRow;
import com.game.match.feature.pb.MatchTournamentMemberRow;
import com.game.match.tournament.TournamentLaunches.IntermissionAction;
import com.game.match.tournament.TournamentLaunches.LostGame;
import com.game.match.tournament.TournamentStore.LaunchSpec;
import com.game.proto.TournamentLeylineElement;
import com.game.proto.eBattleOutcome;
import com.game.proto.match.TournamentMatchState;
import com.game.proto.match.TournamentMatchView;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 按下开始、等待单配对、绑定开打、没打成怎么退回、局间开局；向量与 Go 版 {@code authority/tournament_launch_test.go} 相同。 */
class TournamentLaunchTest {

    private static final long MIN = 60_000;

    private final TournamentFixture f = new TournamentFixture();

    @AfterEach
    void close() {
        f.close();
    }

    // ---- 纯判定 ----

    private static final List<Long> A = List.of(11L, 12L, 13L);
    private static final List<Long> B = List.of(21L, 22L, 23L);

    private static MatchTournamentMatchRow inBattle(int phase, int winsA) {
        return MatchTournamentMatchRow.newBuilder().setMatchId(7).setPhase(phase).setState(IN_BATTLE).setSquadAId(1).setSquadBId(2)
                .setLineupA(TournamentLaunches.encode(A)).setLineupB(TournamentLaunches.encode(B)).setReadyA(true).setReadyB(true)
                .setBattleId(99).setScheduledStartMs(5_000).setUpdatedMs(9_000).setBestOf(3).setWinsA(winsA).build();
    }

    /** 断言重开之后的样子：两边的队、就绪、阵容、局间到点、开局时刻与完结时刻。 */
    private static void assertReopened(MatchTournamentMatchRow row, LostGame cause, boolean absentA, boolean absentB, int state,
                                       long squadA, long squadB, boolean readyA, boolean readyB, List<Long> lineupA, List<Long> lineupB,
                                       long intermissionMs, long scheduledMs, long finishedMs) {
        MatchTournamentMatchRow before = row.toBuilder().build();
        MatchTournamentMatchRow next = TournamentLaunches.reopen(row, cause, absentA, absentB, 10_000, MIN);
        assertThat(next).isEqualTo(row.toBuilder().setBattleId(0).setUpdatedMs(10_000).setState(state).setSquadAId(squadA).setSquadBId(squadB)
                .setReadyA(readyA).setReadyB(readyB).setLineupA(TournamentLaunches.encode(lineupA)).setLineupB(TournamentLaunches.encode(lineupB))
                .setIntermissionDeadlineMs(intermissionMs).setScheduledStartMs(scheduledMs).setFinishedMs(finishedMs).build());
        assertThat(row).isEqualTo(before);
    }

    @Test
    void 没打成的一局_按阶段与原因退回() {
        MatchTournamentMatchRow qualifier = inBattle(PHASE_QUALIFIER, 0);
        assertReopened(qualifier, LostGame.LAUNCH_FAILED, false, false, WAITING, 1, 0, true, false, A, List.of(), 0, 5_000, 0);
        assertReopened(qualifier, LostGame.LAUNCH_FAILED, true, false, WAITING, 2, 0, true, false, B, List.of(), 0, 5_000, 0);
        assertReopened(qualifier, LostGame.LAUNCH_FAILED, true, true, FORFEIT, 1, 0, true, false, A, List.of(), 0, 5_000, 10_000);
        assertReopened(qualifier, LostGame.VOIDED, false, false, FORFEIT, 1, 0, true, false, A, List.of(), 0, 5_000, 10_000);
        assertReopened(inBattle(PHASE_WARMUP, 0), LostGame.LAUNCH_FAILED, false, false, FORFEIT, 1, 0, true, false, A, List.of(), 0, 5_000, 10_000);

        MatchTournamentMatchRow first = inBattle(PHASE_KNOCKOUT, 0);
        assertReopened(first, LostGame.VOIDED, false, false, WAITING, 1, 2, false, false, A, B, 0, 5_000, 0);
        assertReopened(first, LostGame.LAUNCH_FAILED, false, true, WAITING, 1, 2, true, false, A, B, 0, 5_000, 0);
        assertReopened(first, LostGame.LAUNCH_FAILED, false, false, WAITING, 1, 2, false, false, A, B, 0, 5_000, 0);

        MatchTournamentMatchRow second = inBattle(PHASE_KNOCKOUT, 1);
        assertReopened(second, LostGame.VOIDED, false, false, INTERMISSION, 1, 2, false, false, A, B, 70_000, 70_000, 0);
        assertReopened(second, LostGame.LAUNCH_FAILED, true, false, INTERMISSION, 1, 2, false, false, A, B, 25_000, 5_000, 0);
    }

    @Test
    void 行版本取时钟但严格递增() {
        assertThat(TournamentSql.nextStamp(1_000, 500)).isEqualTo(1_000);
        assertThat(TournamentSql.nextStamp(1_000, 1_000)).isEqualTo(1_001);
        assertThat(TournamentSql.nextStamp(1_000, 1_200)).isEqualTo(1_201);
    }

    @Test
    void 局间到点_双方能打就开_只有一方凑不齐过了宽限才判负() {
        long start = 100_000;
        long grace = start + TournamentLaunches.NO_SHOW_GRACE_MS;
        assertThat(TournamentLaunches.intermissionAction(true, true, true, start, start)).isEqualTo(IntermissionAction.LAUNCH);
        assertThat(TournamentLaunches.intermissionAction(true, true, false, grace, start)).as("没有共同机房不判任何一方").isEqualTo(IntermissionAction.RETRY);
        assertThat(TournamentLaunches.intermissionAction(true, false, false, grace - 1, start)).isEqualTo(IntermissionAction.RETRY);
        assertThat(TournamentLaunches.intermissionAction(true, false, false, grace, start)).isEqualTo(IntermissionAction.NO_SHOW_B);
        assertThat(TournamentLaunches.intermissionAction(false, true, false, grace, start)).isEqualTo(IntermissionAction.NO_SHOW_A);
        assertThat(TournamentLaunches.intermissionAction(false, false, false, grace + 1_000_000, start)).isEqualTo(IntermissionAction.RETRY);
    }

    @Test
    void 等待单能不能配_海选只要不同队_热身的定向约战只配点名的那队() {
        assertThat(TournamentLaunches.mayPair(PHASE_QUALIFIER, entry(5, 0), entry(5, 0))).isFalse();
        assertThat(TournamentLaunches.mayPair(PHASE_QUALIFIER, entry(5, 0), entry(6, 0))).isTrue();
        assertThat(TournamentLaunches.mayPair(PHASE_WARMUP, entry(5, 0), entry(6, 0))).isTrue();
        assertThat(TournamentLaunches.mayPair(PHASE_WARMUP, entry(5, 6), entry(6, 0))).isTrue();
        assertThat(TournamentLaunches.mayPair(PHASE_WARMUP, entry(5, 7), entry(6, 0))).isFalse();
        assertThat(TournamentLaunches.mayPair(PHASE_WARMUP, entry(5, 0), entry(6, 7))).isFalse();

        assertThat(TournamentLaunches.entryStageOpen(QUALIFIER, PHASE_QUALIFIER)).isTrue();
        assertThat(TournamentLaunches.entryStageOpen(REGISTRATION, PHASE_QUALIFIER)).isFalse();
        assertThat(TournamentLaunches.entryStageOpen(REGISTRATION, PHASE_WARMUP)).isTrue();
        assertThat(TournamentLaunches.entryStageOpen(QUALIFIER, PHASE_WARMUP)).isTrue();
        assertThat(TournamentLaunches.entryStageOpen(KNOCKOUT, PHASE_WARMUP)).isFalse();
    }

    private static MatchTournamentMatchRow entry(long squad, long target) {
        return MatchTournamentMatchRow.newBuilder().setSquadAId(squad).setSquadBId(target).build();
    }

    @Test
    void 能不能开战_人人有探测且不在忙_而且至少有一个共同机房() {
        TournamentFighters fighters = new TournamentFighters(
                Map.of(1L, Set.of(10, 20), 2L, Set.of(20), 3L, Set.of(10), 4L, Set.of(20), 5L, Set.of(20)), Set.of(5L));
        assertThat(fighters.canFight(List.of(1L, 2L))).isTrue();
        assertThat(fighters.canFight(List.of(1L, 2L), List.of(4L))).isTrue();
        assertThat(fighters.canFight(List.of(1L, 2L), List.of(3L))).as("没有共同机房").isFalse();
        assertThat(fighters.canFight(List.of(1L, 6L))).as("没有探测").isFalse();
        assertThat(fighters.canFight(List.of(1L, 5L))).as("正在别处").isFalse();
        assertThat(fighters.canFight(List.of(1L, 2L), List.of())).isFalse();
        assertThat(fighters.canFight()).isFalse();
        assertThat(fighters.probed(List.of(1L, 5L))).as("在忙的人探测仍有效，单不撤").isTrue();
        assertThat(fighters.probed(List.of(1L, 6L))).isFalse();
        assertThat(fighters.probed(List.of())).isFalse();
    }

    @Test
    void 出战阵容_不指定按首发位_指定的要正好都是队员() throws Exception {
        List<MatchTournamentMemberRow> members = List.of(member(101, 1), member(102, 2), member(103, 3), member(104, 0));
        assertThat(TournamentLaunches.resolveLineup(members, List.of(), 3)).containsExactly(101L, 102L, 103L);
        assertThat(TournamentLaunches.resolveLineup(members, List.of(101L, 102L, 104L), 3)).containsExactly(101L, 102L, 104L);
        assertThat(tip(() -> TournamentLaunches.resolveLineup(members, List.of(101L, 102L, 999L), 3))).isEqualTo(kMatchTournamentLineupInvalid_VALUE);
        assertThat(tip(() -> TournamentLaunches.resolveLineup(members, List.of(101L, 101L, 102L), 3))).isEqualTo(kMatchTournamentLineupInvalid_VALUE);
        assertThat(tip(() -> TournamentLaunches.resolveLineup(members.subList(0, 2), List.of(), 3))).isEqualTo(kMatchTournamentMemberNotEnough_VALUE);
    }

    private static MatchTournamentMemberRow member(long playerId, int slot) {
        return MatchTournamentMemberRow.newBuilder().setPlayerId(playerId).setStarterSlot(slot).build();
    }

    // ---- 海选 ----

    @Test
    void 海选_先挂的做主_后按的当场开局_结果记分且不重复记() throws Exception {
        f.register(101, 1);
        f.register(102, 11);
        assertThat(tip(() -> f.store.prepareMatch(1, 0, List.of(), 5_001))).as("还没到海选").isEqualTo(kMatchTournamentStageClosed_VALUE);
        f.toQualifier();
        assertThat(tip(() -> f.store.prepareMatch(2, 0, List.of(), 5_001))).isEqualTo(kMatchTournamentNotCaptain_VALUE);

        TournamentMatchView waiting = f.start(1, 0);
        assertThat(waiting.getState()).isEqualTo(TournamentMatchState.TOURNAMENT_MATCH_STATE_WAITING_OPPONENT);
        assertThat(waiting.getBattleId()).isZero();
        f.now.incrementAndGet();
        TournamentMatchView started = f.start(11, 0);
        assertThat(started.getMatchId()).as("用先挂的那张单").isEqualTo(waiting.getMatchId());
        assertThat(started.getState()).isEqualTo(TournamentMatchState.TOURNAMENT_MATCH_STATE_IN_BATTLE);
        assertThat(List.of(started.getSquadAId(), started.getSquadBId())).containsExactly(101L, 102L);
        assertThat(f.match(started.getMatchId()).getState()).isEqualTo(IN_BATTLE);

        var event = TournamentFixture.result(started.getBattleId(), eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN, 6);
        assertThat(f.apply(event)).isTrue();
        assertThat(f.apply(event)).as("重投不重复记分").isFalse();
        assertThat(f.squad(101).getQualifierLosses()).isEqualTo(1);
        assertThat(f.squad(102).getQualifierPoints()).isEqualTo(TournamentFixture.TABLES.rule().getQualifierWinPoints());
        assertThat(f.squad(102).getQualifierPlayed()).isEqualTo(1);
    }

    @Test
    void 海选_同一对交手有上限_场次打满不再收() throws Exception {
        f.register(101, 1);
        f.register(102, 11);
        f.toQualifier();
        for (int game = 1; game <= 2; game++) { // 全服不超过四队时同一对可以打两场
            f.start(1, 0);
            f.finish(f.start(11, 0).getBattleId(), true);
        }
        f.start(1, 0);
        assertThat(f.start(11, 0).getBattleId()).as("第三次不再配").isZero();

        f.qualifierRecord(101, TournamentFixture.TABLES.rule().getQualifierMaxMatches(), 0, 0);
        assertThat(tip(() -> f.store.prepareMatch(1, 0, List.of(), 5_001))).isEqualTo(kMatchTournamentQualifierLimit_VALUE);
    }

    @Test
    void 海选_自己凑不齐不让挂_开不出局就退回等待不判负() throws Exception {
        f.register(101, 1);
        f.register(102, 11);
        f.toQualifier();
        f.busy.add(2L);
        assertThat(tip(() -> f.store.prepareMatch(1, 0, List.of(), 5_001))).isEqualTo(kTeamMemberNotReady_VALUE);
        f.busy.clear();

        long match = f.start(1, 0).getMatchId();
        f.now.incrementAndGet();
        TournamentService broken = f.service(spec -> {
            throw new IllegalStateException("no room");
        }, null, null, false);
        List<LaunchSpec> ready = readyPair(11);
        assertThat(broken.launch(ready.getFirst())).isZero();
        assertThat(f.match(match).getState()).isEqualTo(WAITING);
        assertThat(f.match(match).getSquadBId()).isZero();
        assertThat(f.squad(101).getQualifierPlayed() + f.squad(102).getQualifierPlayed()).isZero();
    }

    /** 队长登记海选并当场配对，配成的不开局，留给用例自己绑定或放掉。 */
    private List<LaunchSpec> readyPair(long captain) throws SQLException {
        f.store.prepareMatch(captain, 0, List.of(), f.ids.incrementAndGet());
        List<LaunchSpec> out = new ArrayList<>();
        f.store.pair(PHASE_QUALIFIER, f.sql.read(c -> TournamentSql.squadIdOf(c, 1, captain)), out);
        return out;
    }

    /** 两支已报名的队进海选并配成一对、已就绪还没开局。 */
    private LaunchSpec readyQualifier() throws SQLException {
        f.register(101, 1);
        f.register(102, 11);
        f.toQualifier();
        readyPair(1);
        f.now.incrementAndGet();
        return readyPair(11).getFirst();
    }

    @Test
    void 就绪之后只有那一次能绑定_作废的局不计交手也不计场次() throws Exception {
        LaunchSpec spec = readyQualifier();
        long knockoutMs = f.season().getKnockoutStartMs();
        assertThatThrownBy(() -> f.store.advanceSeason(knockoutMs, f.ids::incrementAndGet))
                .as("还有海选局已就绪，不切淘汰赛").isInstanceOf(TournamentSeasons.GamesInFlightException.class);

        LaunchSpec stale = new LaunchSpec(spec.view(), spec.readyMs() - 1, spec.battleConfigId(), spec.teamA(), spec.teamB());
        assertThat(f.bind(stale, 8_000)).as("不是这次就绪").isFalse();
        assertThat(f.bind(spec, 8_001)).isTrue();
        assertThat(f.bind(spec, 8_002)).as("只能绑一次").isFalse();
        assertThat(f.db.count("match_tournament_match_game")).isEqualTo(1);
        assertThatThrownBy(() -> f.store.advanceSeason(knockoutMs, f.ids::incrementAndGet)).isInstanceOf(TournamentSeasons.GamesInFlightException.class);

        f.sql.inTx(c -> {
            f.store.releaseBattle(c, 8_001, true, List.of());
            return null;
        });
        assertThat(f.match(spec.matchId()).getState()).isEqualTo(FORFEIT);
        assertThat(f.match(spec.matchId()).getBattleId()).isZero();
        assertThat(f.db.count("match_tournament_match_game")).isZero();
        assertThat(f.apply(TournamentFixture.result(8_001, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 6))).as("作废以后才到的结果").isFalse();
        assertThat(f.squad(101).getQualifierPlayed()).isZero();
        f.store.advanceSeason(knockoutMs, f.ids::incrementAndGet);
        assertThat(f.season().getStage()).isEqualTo(KNOCKOUT);
    }

    @Test
    void 就绪超时由驱动放掉_重新就绪以后旧的那次绑不上_缺席的一方让出原单() throws Exception {
        LaunchSpec spec = readyQualifier();
        f.store.releaseStale();
        assertThat(f.match(spec.matchId()).getState()).as("没到时候不放").isEqualTo(READY);
        f.now.addAndGet(2 * TournamentLaunches.STALE_READY_MS);
        f.store.releaseStale();
        assertThat(f.match(spec.matchId()).getState()).isEqualTo(WAITING);
        assertThat(f.match(spec.matchId()).getSquadAId()).isEqualTo(101);

        LaunchSpec again = readyPair(11).getFirst();
        assertThat(again.matchId()).isEqualTo(spec.matchId());
        assertThat(again.readyMs()).isGreaterThan(spec.readyMs());
        f.store.release(spec);
        assertThat(f.match(spec.matchId()).getState()).as("旧的那次释放不影响新的").isEqualTo(READY);
        assertThat(f.bind(spec, 8_000)).isFalse();
        assertThat(f.bind(again, 8_001)).isTrue();

        f.sql.inTx(c -> {
            f.store.releaseBattle(c, 8_001, false, List.of(1L)); // 101 队长没到场
            return null;
        });
        MatchTournamentMatchRow left = f.match(spec.matchId());
        assertThat(left.getState()).isEqualTo(WAITING);
        assertThat(left.getSquadAId()).as("到场的那队接着等").isEqualTo(102);
        assertThat(TournamentLaunches.lineupA(left)).containsExactly(11L, 12L, 13L);
    }

    @Test
    void 驱动兜底_不碰刚登记的单_跳过离线的_撤掉离线的() throws Exception {
        f.register(101, 1);
        f.register(102, 11);
        f.register(103, 21);
        f.toQualifier();
        long first = f.start(1, 0).getMatchId();
        f.offline.add(12L);
        f.now.incrementAndGet();
        // 102 有人离线：挂不上，直接写一张当作他们掉线前登记的
        long offlineEntry = 4_002;
        f.sql.inTx(c -> {
            TournamentSql.DB.insert(c, f.match(first).toBuilder().setMatchId(offlineEntry).setSquadAId(102)
                    .setLineupA(TournamentLaunches.encode(List.of(11L, 12L, 13L))).build());
            return null;
        });
        f.store.prepareMatch(21, 0, List.of(), 4_003);

        List<LaunchSpec> out = new ArrayList<>();
        f.store.pair(PHASE_QUALIFIER, 0, out);
        assertThat(out).as("都是刚登记的，留给按下开始的那次请求").isEmpty();
        f.now.addAndGet(TournamentLaunches.FRESH_ENTRY_MS);
        f.store.pair(PHASE_QUALIFIER, 0, out);
        assertThat(out).singleElement().satisfies(spec -> {
            assertThat(spec.matchId()).isEqualTo(first);
            assertThat(spec.teamA()).containsExactly(1L, 2L, 3L);
            assertThat(spec.teamB()).containsExactly(21L, 22L, 23L);
            assertThat(spec.readyMs()).isEqualTo(f.now.get());
        });
        assertThat(f.match(4_003).getState()).as("后挂的那张关掉").isEqualTo(FORFEIT);
        assertThat(f.match(offlineEntry).getState()).isEqualTo(WAITING);
        f.store.withdrawOffline();
        assertThat(f.match(offlineEntry).getState()).isEqualTo(FORFEIT);
    }

    @Test
    void 池子超过一次读的张数_点名约战照样配得上_每一张都轮得到() throws Exception {
        f.draft(101, 1);
        f.draft(102, 11);
        Snowflake ids = new Snowflake(1); // 与正式环境同一种号：打散的，读到哪一段与挂单先后无关
        int others = TournamentLaunches.PAIR_POOL + 50;
        long now = f.now.get();
        long knockoutMs = f.season().getKnockoutStartMs();
        // 别的队全都离线：配不上，只占位置
        LongStream.range(0, others).forEach(i -> f.offline.add(50_000 + i));
        f.sql.inTx(c -> {
            for (int i = 0; i < others; i++) {
                TournamentSql.DB.insert(c, MatchTournamentMatchRow.newBuilder().setMatchId(ids.nextId()).setSeasonId(1)
                        .setPhase(PHASE_WARMUP).setState(WAITING).setSquadAId(60_000 + i).setReadyA(true)
                        .setLineupA(TournamentLaunches.encode(List.of(50_000L + i, 50_000L + i, 50_000L + i)))
                        .setScheduledStartMs(now).setDeadlineMs(knockoutMs).setUpdatedMs(now).setBestOf(1).setCurrentGameIndex(1).build());
            }
            return null;
        });
        long target = f.store.prepareWarmup(1, 102, 0, List.of(), ids.nextId()).getMatchId();
        f.store.prepareWarmup(11, 0, 0, List.of(), ids.nextId());
        List<LaunchSpec> out = new ArrayList<>();
        f.store.pair(PHASE_WARMUP, 102, out);
        assertThat(out).singleElement().satisfies(spec -> assertThat(spec.view().getSquadAId() + spec.view().getSquadBId()).isEqualTo(203));
        assertThat(f.match(target).getState()).isIn(READY, FORFEIT);

        for (int pass = 0; pass < 100 && waiting(PHASE_WARMUP) > 0; pass++) {
            f.store.withdrawOffline(); // 每次从随机的号读起
        }
        assertThat(waiting(PHASE_WARMUP)).as("一百次以内每张都读到过").isZero();
    }

    private long waiting(int phase) throws SQLException {
        return f.sql.read(c -> TournamentSql.number(c, "SELECT COUNT(*) FROM match_tournament_match WHERE phase=? AND state=?", phase, WAITING));
    }

    // ---- 热身 ----

    @Test
    void 热身_听先挂的人选的灵脉_不计积分_不等战队行上的锁() throws Exception {
        f.draft(101, 1);
        f.register(102, 11);
        f.store.prepareWarmup(1, 0, TournamentLeylineElement.TOURNAMENT_LEYLINE_FIRE_VALUE, List.of(), 5_001);
        f.now.incrementAndGet();
        f.store.prepareWarmup(11, 0, TournamentLeylineElement.TOURNAMENT_LEYLINE_WOOD_VALUE, List.of(), 5_002);
        List<LaunchSpec> out = new ArrayList<>();
        f.sql.inTx(c -> {
            TournamentSql.lockSquad(c, 101); // 队长此刻在改名单：热身只读战队行，不等他
            TournamentSql.lockSquad(c, 102);
            f.store.pair(PHASE_WARMUP, 102, out);
            return null;
        });
        LaunchSpec spec = out.getFirst();
        assertThat(spec.view().getCurrentLeylineElement()).isEqualTo(TournamentLeylineElement.TOURNAMENT_LEYLINE_FIRE);
        assertThat(spec.toBattleContext(3).getIsWarmup()).isTrue();
        long battleId = f.launcher.launch(spec);
        f.finish(battleId, true);
        assertThat(f.match(spec.matchId()).getWinnerSquadId()).isEqualTo(101);
        assertThat(f.squad(102).getQualifierPlayed()).isZero();
        assertThat(f.squad(102).getHonorBits()).isZero();
    }

    @Test
    void 热身_关着或对手不合适都拒_淘汰赛期不收() throws Exception {
        f.register(101, 1);
        f.player(9, 20);
        f.store.createSquad(9, name(9), 1, "孤云", 0, 109);
        assertThat(tip(() -> f.store.prepareWarmup(1, 101, 0, List.of(), 5_001))).as("约自己").isEqualTo(kMatchTournamentWarmupUnavailable_VALUE);
        assertThat(tip(() -> f.store.prepareWarmup(1, 109, 0, List.of(), 5_001))).as("对方人不够").isEqualTo(kMatchTournamentWarmupUnavailable_VALUE);
        assertThat(tip(() -> f.store.prepareWarmup(1, 404, 0, List.of(), 5_001))).as("没有这支队").isEqualTo(kMatchTournamentWarmupUnavailable_VALUE);
        assertThat(tip(() -> f.store.prepareWarmup(9, 0, 0, List.of(), 5_001))).isEqualTo(kMatchTournamentMemberNotEnough_VALUE);
        f.toQualifier();
        f.toKnockout();
        assertThat(tip(() -> f.store.prepareWarmup(1, 0, 0, List.of(), 5_001))).isEqualTo(kMatchTournamentStageClosed_VALUE);
        try (TournamentFixture off = new TournamentFixture(TournamentFixture.tables(rule -> rule.setWarmupSparEnabled(false)))) {
            off.draft(101, 1);
            assertThat(tip(() -> off.store.prepareWarmup(1, 0, 0, List.of(), 5_001))).isEqualTo(kMatchTournamentWarmupUnavailable_VALUE);
        }
    }

    // ---- 淘汰赛 ----

    @Test
    void 淘汰赛_对方凑不齐就撤掉它的就绪_已在打的原样返回_过了截止不再开() throws Exception {
        MatchTournamentMatchRow semi = f.bracketOf(4).getFirst(); // 101 对 104
        assertThat(f.start(1, semi.getMatchId()).getReadyA()).isTrue();
        f.offline.add(2L);
        TournamentMatchView waiting = f.start(31, semi.getMatchId());
        assertThat(waiting.getReadyA()).as("先按过开始的一方掉线了").isFalse();
        assertThat(waiting.getReadyB()).isTrue();
        assertThat(waiting.getBattleId()).isZero();
        f.offline.clear();
        TournamentMatchView started = f.start(1, semi.getMatchId());
        assertThat(started.getBattleId()).isNotZero();
        assertThat(f.store.prepareMatch(31, semi.getMatchId(), List.of(), 0).match().getBattleId()).isEqualTo(started.getBattleId());
        assertThat(tip(() -> f.store.prepareMatch(11, semi.getMatchId(), List.of(), 0))).as("不是自己的场").isEqualTo(kMatchTournamentMatchNotReady_VALUE);

        long other = f.bracket().get(1).getMatchId();
        f.now.set(f.match(other).getDeadlineMs());
        assertThat(tip(() -> f.store.prepareMatch(11, other, List.of(), 0))).isEqualTo(kMatchTournamentMatchNotReady_VALUE);
    }

    @Test
    void 淘汰赛_不带对局号按自己最早的一场_阵容可以换替补() throws Exception {
        f.bracketOf(4);
        TournamentMatchView mine = f.store.prepareMatch(31, 0, List.of(33L, 32L, 31L), 0).match();
        assertThat(mine.getSquadBId()).as("B 位的队也找得到自己的场").isEqualTo(104);
        assertThat(TournamentLaunches.lineupB(f.match(mine.getMatchId()))).containsExactly(33L, 32L, 31L);
    }

    @Test
    void 三局两胜_局间到点由驱动开下一局_一方缺席过了宽限判负这一局() throws Exception {
        MatchTournamentMatchRow semi = f.bracketOf(4).getFirst();
        long id = semi.getMatchId();
        f.play(semi, true);
        MatchTournamentMatchRow between = f.match(id);
        assertThat(between.getState()).isEqualTo(INTERMISSION);
        assertThat(between.getCurrentGameIndex()).isEqualTo(2);
        assertThat(between.getIntermissionDeadlineMs()).isEqualTo(f.now.get() + TournamentFixture.TABLES.intermissionMs());
        List<LaunchSpec> out = new ArrayList<>();
        f.store.takeDueIntermissions(out);
        assertThat(out).as("没到点").isEmpty();

        f.offline.add(31L);
        f.now.set(between.getIntermissionDeadlineMs());
        f.store.takeDueIntermissions(out);
        assertThat(out).isEmpty();
        assertThat(f.match(id).getIntermissionDeadlineMs()).as("过一会儿再试").isEqualTo(f.now.get() + TournamentLaunches.RETRY_MS);
        f.now.set(between.getScheduledStartMs() + TournamentLaunches.NO_SHOW_GRACE_MS);
        f.store.takeDueIntermissions(out);
        assertThat(out).isEmpty();
        MatchTournamentMatchRow done = f.match(id);
        assertThat(done.getState()).as("判负收场的系列赛").isEqualTo(FORFEIT);
        assertThat(done.getWinnerSquadId()).isEqualTo(101);
        assertThat(done.getWinsA()).isEqualTo(2);
        assertThat(f.squad(101).getHonorBits() & TournamentRules.HONOR_BIT_SWEEP).as("判负赢来的不算零封").isZero();
        assertThat(f.bracket().get(2).getSquadAId()).as("胜者进决赛").isEqualTo(101);
    }

    @Test
    void 局间开局沿用上次的阵容_有人已不在队里就按首发重排() throws Exception {
        MatchTournamentMatchRow semi = f.bracketOf(4).getFirst();
        f.play(semi, true);
        f.sql.inTx(c -> {
            TournamentSql.DB.updateByPk(c, f.match(semi.getMatchId()).toBuilder().setLineupA(TournamentLaunches.encode(List.of(1L, 2L, 999L))).build());
            return null;
        });
        f.nextGame(semi.getMatchId());
        MatchTournamentMatchRow second = f.match(semi.getMatchId());
        assertThat(second.getState()).isEqualTo(IN_BATTLE);
        assertThat(TournamentLaunches.lineupA(second)).containsExactly(1L, 2L, 3L);
        List<Long> games = f.sql.read(c -> TournamentSql.gameBattleIds(c, semi.getMatchId()));
        assertThat(games).hasSize(2);
    }

    @Test
    void 禁灵脉_首局就绪之前可以反复改_开打以后与一局定胜负都不收() throws Exception {
        MatchTournamentMatchRow semi = f.bracketOf(4).getFirst();
        long id = semi.getMatchId();
        assertThat(tip(() -> f.store.banLeyline(2, id, 1))).isEqualTo(kMatchTournamentNotCaptain_VALUE);
        f.store.banLeyline(1, id, 1);
        TournamentMatchView banned = f.store.banLeyline(1, id, 2);
        assertThat(banned.getBannedLeylineAValue()).as("再禁一次就换成新的").isEqualTo(2);
        banned = f.store.banLeyline(31, id, 4);
        assertThat(banned.getBannedLeylineBValue()).isEqualTo(4);
        assertThat(banned.getLeylineSequenceValueList()).hasSize(3).doesNotContain(2, 4);
        assertThat(banned.getCurrentLeylineElementValue()).isEqualTo(banned.getLeylineSequenceValue(0));
        f.play(f.match(id), true);
        assertThat(tip(() -> f.store.banLeyline(1, id, 3))).isEqualTo(kMatchTournamentMatchNotReady_VALUE);
        assertThat(tip(() -> f.store.banLeyline(1, f.bracket().get(2).getMatchId(), 3))).as("决赛对手还没出来").isEqualTo(kMatchTournamentMatchNotReady_VALUE);
    }

    @Test
    void 开局规格_带上局序比分灵脉与两队_开打后的视图不改原件() throws Exception {
        long id = f.bracketOf(4).getFirst().getMatchId();
        f.store.prepareMatch(1, id, List.of(), 0);
        LaunchSpec spec = f.store.prepareMatch(31, id, List.of(), 0).launch();
        assertThat(spec.gameIndex()).isEqualTo(1);
        var context = spec.toBattleContext(3);
        assertThat(context.getSquadAId()).isEqualTo(101);
        assertThat(context.getSquadBName()).isEqualTo("战队104");
        assertThat(context.getBestOf()).isEqualTo(3);
        assertThat(context.getSkillBanSlotsPerTeam()).isEqualTo(3);
        assertThat(context.getIsWarmup()).isFalse();
        TournamentMatchView launched = spec.launched(77);
        assertThat(launched.getBattleId()).isEqualTo(77);
        assertThat(launched.getState()).isEqualTo(TournamentMatchState.TOURNAMENT_MATCH_STATE_IN_BATTLE);
        assertThat(spec.view().getBattleId()).isZero();
        assertThat(f.store.loadSquadCaptains(101, 104)).isEqualTo(new HashSet<>(List.of(1L, 31L)));
    }
}
